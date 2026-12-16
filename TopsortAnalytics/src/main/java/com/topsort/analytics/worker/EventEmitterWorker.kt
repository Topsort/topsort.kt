package com.topsort.analytics.worker

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.topsort.analytics.Cache
import com.topsort.analytics.CacheUnreadableException
import com.topsort.analytics.DiscardReason
import com.topsort.analytics.EMITTER_BATCH_WORK_NAME
import com.topsort.analytics.EMITTER_WORK_NAME
import com.topsort.analytics.EVENT_TYPE_BY_JSON_KEY
import com.topsort.analytics.EXTRA_RECORD_ID
import com.topsort.analytics.PendingRecord
import com.topsort.analytics.model.EventType
import com.topsort.analytics.service.TopsortAnalyticsHttpService
import org.json.JSONObject

/**
 * Sends every cached record, packed into requests of at most [MAX_EVENTS_PER_TYPE] events per
 * type, and keeps going until the cache is empty or a send fails.
 *
 * One request carries many events, and the API rejects the whole request when any of them is
 * invalid. Its 400 lists each rejected event by position, so only those are discarded and the rest
 * are sent again straight away. That is safe because the API answers a 400 before it produces
 * anything. A permanent failure that names no event is sent again one record at a time, and only
 * a record that fails alone is discarded.
 */
internal class EventEmitterWorker(
    context: Context,
    params: WorkerParameters
) : Worker(
    context,
    params
) {

    init {
        Cache.initialize(context)
    }

    override fun doWork(): Result {
        // A unit enqueued per record by an earlier version. Sending from it as well would run two
        // batches at once, and both could send the same record: the API would count it twice.
        if (inputData.keyValueMap.containsKey(EXTRA_RECORD_ID)) {
            enqueue(WorkManager.getInstance(applicationContext))
            return Result.success()
        }

        repeat(MAX_READS_PER_RUN) {
            // A stopped thread is not interrupted. WorkManager may already be running another
            // unit over this cache, and the events API does not deduplicate, so this one stops
            // before the next read or send.
            if (isStopped) return Result.retry()
            val generation = Cache.deliveryGeneration()
            val pending = try {
                Cache.pendingRecords(MAX_RECORDS_PER_READ).let {
                    // The backlog would most likely get the same 401 again, so send only the oldest
                    // record. Without that probe nothing could ever clear the mark, and a 401 for a key
                    // that still works would silence an install that keeps passing the same key.
                    if (Cache.isTokenRejected()) it.take(1) else it
                }
            } catch (e: CacheUnreadableException) {
                Log.e(TAG, "Could not read the cache", e)
                return retryOrStop()
            }
            if (pending.isEmpty()) {
                // An event stored during this read is not in [pending]. The next pass picks it up.
                // One stored after this check still waits for the next report or setup().
                if (Cache.deliveryGeneration() == generation) return Result.success()
            } else {
                val records = mutableListOf<BatchedRecord>()
                for (record in pending) {
                    if (isStopped) return Result.retry()
                    readRecord(record)?.let { records += it }
                }
                for (batch in packBatches(records)) {
                    if (isStopped) return Result.retry()
                    deliver(batch)?.let { return it }
                }
            }
        }
        // Whatever is still cached goes out with the next report or the next setup().
        return Result.success()
    }

    /** Null when the record is gone, or unparseable and so discarded here. */
    private fun readRecord(record: PendingRecord): BatchedRecord? {
        val body: JSONObject? = try {
            when (record.eventType) {
                EventType.Impression -> Cache.readImpression(record.recordId)?.toJsonObject()
                EventType.Click -> Cache.readClick(record.recordId)?.toJsonObject()
                EventType.Purchase -> Cache.readPurchase(record.recordId)?.toJsonObject()
                EventType.PageView -> Cache.readPageView(record.recordId)?.toJsonObject()
                EventType.Render -> Cache.readRender(record.recordId)?.toJsonObject()
            }
        } catch (e: Exception) {
            // JSONException is the usual case. A body can also fail later, for example
            // EntityType.valueOf on a type this version does not know. Either way the record can
            // never be sent, and left in place it would fail every later record in the same read.
            Cache.discard(record.recordId, DiscardReason.UNPARSEABLE_BODY, e.message)
            return null
        }
        val arrayKey = JSON_KEY_BY_EVENT_TYPE.getValue(record.eventType)
        return body?.let { BatchedRecord(record.recordId, arrayKey, it.getJSONArray(arrayKey)) }
    }

    /**
     * Sends [first], and on a 400 that lists the rejected events, what is left of it, until nothing
     * is left. Every such round discards at least one event, so it ends. Null when the work should
     * go on to the next batch, or the [Result] to stop with.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun deliver(first: EventBatch): Result? {
        var batch = first
        while (batch.records.isNotEmpty()) {
            if (isStopped) return Result.retry()
            val sentWith = Cache.token
            val response = try {
                TopsortAnalyticsHttpService.service.reportEvents(batch.toJsonObject().toString())
            } catch (e: Exception) {
                Log.e(TAG, "Exception reporting ${batch.eventCount} event(s)", e)
                return giveUpOrRetry(batch)
            }

            when (toSendResult(response.code, response.message, batch.eventCount)) {
                SendResult.SUCCESS -> {
                    Cache.deleteEvents(batch.recordIds)
                    // A token that was refused once and now works: the next read goes back to
                    // draining the backlog instead of probing with one record.
                    Cache.acceptToken(sentWith)
                    return null
                }
                // The credentials were refused, not the events. The records stay cached.
                // Remembering the refused token is what keeps a revoked key that never changes
                // from resending the whole backlog on every run: the next one sends one probe.
                SendResult.AUTH_FAILURE -> {
                    Cache.rejectToken(sentWith)
                    return Result.failure()
                }
                SendResult.TRANSIENT_FAILURE -> return giveUpOrRetry(batch)
                SendResult.PERMANENT_FAILURE -> {
                    @Suppress("detekt:MagicNumber")
                    val failures = if (response.code == 400) parseEventFailures(response.body) else null
                    val partition = failures?.let(batch::partition)
                    if (partition == null) return resendOrDiscard(batch)
                    failures.forEach {
                        val rule = listOfNotNull(it.field, it.rule).joinToString(" ")
                        Log.e(TAG, "API rejected ${it.type} at ${it.eventIndices}: ${it.errCode} $rule")
                    }
                    Cache.discardRejected(
                        partition.removedRecordIds,
                        partition.rewrittenRecords.associate {
                            it.recordId to JSONObject().put(it.arrayKey, it.events).toString()
                        },
                        partition.rejectedEventCount,
                    )
                    batch = batch.remaining(partition)
                }
            }
        }
        return null
    }

    /**
     * A permanent failure that did not name the events it rejected. One record is discarded, the
     * same loss as before batching. Several are sent again one at a time, so one bad record does
     * not take the others with it. A record that then fails alone comes back here with nothing
     * left to split.
     */
    private fun resendOrDiscard(batch: EventBatch): Result? {
        if (batch.records.size == 1) {
            Cache.discardAll(batch.recordIds, DiscardReason.PERMANENTLY_REJECTED, batch.eventCount)
            return null
        }
        for (record in batch.records) {
            if (isStopped) return Result.retry()
            deliver(EventBatch(listOf(record)))?.let { return it }
        }
        return null
    }

    /**
     * Retries a transient failure until the attempt budget is spent. Past that, [batch] is deferred
     * and the run continues with whatever was cached behind it. Deferral keeps the records, and
     * keeps them from blocking every later record until the cache evicts them.
     */
    private fun giveUpOrRetry(batch: EventBatch): Result? =
        if (runAttemptCount + 1 < MAX_DELIVERY_ATTEMPTS) {
            Result.retry()
        } else {
            Log.w(TAG, "Giving up for now on ${batch.recordIds} after $MAX_DELIVERY_ATTEMPTS attempts")
            Cache.deferRecords(batch.recordIds)
            null
        }

    /** A read that failed, as opposed to a cache that is empty. Never reported as success. */
    private fun retryOrStop(): Result =
        if (runAttemptCount + 1 < MAX_DELIVERY_ATTEMPTS) {
            Result.retry()
        } else {
            Result.failure()
        }

    @Suppress("detekt:MagicNumber")
    private fun toSendResult(code: Int, message: String, eventCount: Int): SendResult {
        return when {
            code in 200..299 -> SendResult.SUCCESS
            // 401 and 403 reject the API key, not the body. The same records go through once
            // setup() installs a valid key, so discarding them would turn a key problem into lost
            // billable events.
            code == 401 || code == 403 -> {
                Log.e(
                    TAG,
                    "API key rejected reporting $eventCount event(s): $code $message. " +
                        "Events kept; check the token passed to Analytics.setup()",
                )
                SendResult.AUTH_FAILURE
            }
            // 429 and 408 say nothing about the body - the API is asking for the same request
            // later. Discarding either deletes billable events because the server was busy.
            code in 400..499 && code != 408 && code != 429 -> {
                Log.e(TAG, "Permanent failure reporting $eventCount event(s): $code $message")
                SendResult.PERMANENT_FAILURE
            }
            else -> {
                Log.e(TAG, "Transient failure reporting $eventCount event(s): $code $message")
                SendResult.TRANSIENT_FAILURE
            }
        }
    }

    private enum class SendResult {
        SUCCESS,
        PERMANENT_FAILURE,
        AUTH_FAILURE,
        TRANSIENT_FAILURE,
    }

    companion object {
        private const val TAG = "TopsortEventEmitter"

        /**
         * Attempts per enqueue, so a lasting failure does not retry for the life of the process.
         * With the default backoff the last one is about eight minutes in.
         */
        private const val MAX_DELIVERY_ATTEMPTS = 5

        /** Records read from the cache at a time: one full batch for each of the five event types. */
        private const val MAX_RECORDS_PER_READ = 5 * MAX_EVENTS_PER_TYPE

        /**
         * Reads per run. Each one decrypts the whole cache, so a run stops after this many and
         * leaves the rest to the next.
         */
        private const val MAX_READS_PER_RUN = 20

        private val JSON_KEY_BY_EVENT_TYPE = EVENT_TYPE_BY_JSON_KEY.entries.associate { (key, type) -> type to key }

        /**
         * The single entry point for scheduling delivery. The report path and the recovery sweep
         * both route through here.
         *
         * One unique unit for every event, never one per record and never a chain. Two units
         * running at once could both read a record before either deletes it, and the events API
         * does not deduplicate. A chain couples unrelated runs: work appended after a terminal
         * failure is cancelled with it. KEEP leaves a pending or running unit alone, and that unit
         * reads the cache again until it is empty. storeEvent bumps a generation, and the run reads
         * once more before it succeeds when that generation changed, so an event stored while it
         * runs still goes out. Only one stored after that last check waits, still cached, for the
         * next report or setup().
         *
         * Nothing here decides whether an event is too old to send. That depends on the
         * marketplace's attribution window and the campaign's charge type - a CPM impression is
         * billable long after it can attribute - and both live server-side. The client's only
         * bound is how much it can hold, which Cache enforces by capacity.
         */
        fun enqueue(workManager: WorkManager) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(false)
                .setRequiresDeviceIdle(false)
                .build()

            val request = OneTimeWorkRequestBuilder<EventEmitterWorker>()
                .setConstraints(constraints)
                // Tagged so all event work stays queryable as a group, independently of how it is
                // scheduled. Load-bearing for diagnostics and for the tests, not scaffolding.
                .addTag(EMITTER_WORK_NAME)
                .build()

            workManager.enqueueUniqueWork(
                EMITTER_BATCH_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                request,
            )
        }
    }
}
