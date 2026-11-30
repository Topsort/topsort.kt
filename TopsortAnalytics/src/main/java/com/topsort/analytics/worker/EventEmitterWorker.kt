package com.topsort.analytics.worker

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.topsort.analytics.Cache
import com.topsort.analytics.DiscardReason
import com.topsort.analytics.EMITTER_WORK_NAME
import com.topsort.analytics.EXTRA_EVENT_TYPE
import com.topsort.analytics.EXTRA_RECORD_ID
import com.topsort.analytics.model.ClickEvent
import com.topsort.analytics.model.EventType
import com.topsort.analytics.model.ImpressionEvent
import com.topsort.analytics.model.PageViewEvent
import com.topsort.analytics.model.PurchaseEvent
import com.topsort.analytics.model.RenderEvent
import com.topsort.analytics.service.TopsortAnalyticsHttpService
import org.json.JSONException

internal class EventEmitterWorker(
    context: Context,
    params: WorkerParameters
) : Worker(
    context,
    params
) {

    private lateinit var eventType: EventType
    private var recordId = -1L

    init {
        Cache.initialize(context)
    }

    override fun doWork(): Result {
        with (inputData) {
            val eventTypeOrdinal = getInt(EXTRA_EVENT_TYPE, -1)
            recordId = getLong(EXTRA_RECORD_ID, -1)

            if (recordId < 0 || eventTypeOrdinal < 0 || eventTypeOrdinal >= EventType.entries.size) {
                return Result.success()
            }

            eventType = EventType.entries[eventTypeOrdinal]
        }

        // The API already refused this token. Sending would only get the same answer, and the
        // record stays cached until setup() installs a different one.
        if (Cache.isTokenRejected()) return Result.failure()

        val sentWith = Cache.token
        val sendResult = try {
            sendCachedEvent() ?: return Result.success()
        } catch (e: JSONException) {
            // The cached body cannot be turned back into an event, so it can never be sent. Left in
            // place it would be re-read by every sweep for the lifetime of the install.
            Cache.discard(recordId, DiscardReason.UNPARSEABLE_BODY, e.message)
            return Result.success()
        }

        return when (sendResult) {
            SendResult.SUCCESS -> {
                Cache.deleteEvent(recordId)
                Result.success()
            }
            SendResult.PERMANENT_FAILURE -> {
                Cache.discard(recordId, DiscardReason.PERMANENTLY_REJECTED, "$eventType")
                Result.failure()
            }
            // The credentials were refused, not the event. The record stays cached and the sweep
            // run by the next setup() re-enqueues it once that call installs a different token.
            // Remembering the refused one is what keeps a revoked key that never changes from
            // resending the whole backlog on every launch.
            SendResult.AUTH_FAILURE -> {
                Cache.rejectToken(sentWith)
                Result.failure()
            }
            SendResult.TRANSIENT_FAILURE -> {
                // Past the cap the record stays cached; the sweep run by the next setup()
                // re-enqueues it with a fresh attempt count.
                if (runAttemptCount + 1 < MAX_DELIVERY_ATTEMPTS) {
                    Result.retry()
                } else {
                    Log.w(TAG, "Giving up on record $recordId after $MAX_DELIVERY_ATTEMPTS attempts")
                    Result.failure()
                }
            }
        }
    }

    private fun sendCachedEvent(): SendResult? = when (eventType) {
        EventType.Impression -> Cache.readImpression(recordId)?.let(::reportImpression)
        EventType.Click -> Cache.readClick(recordId)?.let(::reportClick)
        EventType.Purchase -> Cache.readPurchase(recordId)?.let(::reportPurchase)
        EventType.PageView -> Cache.readPageView(recordId)?.let(::reportPageView)
        EventType.Render -> Cache.readRender(recordId)?.let(::reportRender)
    }

    private fun reportImpression(impressionEvent: ImpressionEvent): SendResult {
        return try {
            val response = TopsortAnalyticsHttpService.service.reportImpression(impressionEvent)
            toSendResult(response.code, response.message, "impression")
        } catch (e: Exception) {
            Log.e(TAG, "Exception reporting impression", e)
            SendResult.TRANSIENT_FAILURE
        }
    }

    private fun reportClick(clickEvent: ClickEvent): SendResult {
        return try {
            val response = TopsortAnalyticsHttpService.service.reportClick(clickEvent)
            toSendResult(response.code, response.message, "click")
        } catch (e: Exception) {
            Log.e(TAG, "Exception reporting click", e)
            SendResult.TRANSIENT_FAILURE
        }
    }

    private fun reportPurchase(purchaseEvent: PurchaseEvent): SendResult {
        return try {
            val response = TopsortAnalyticsHttpService.service.reportPurchase(purchaseEvent)
            toSendResult(response.code, response.message, "purchase")
        } catch (e: Exception) {
            Log.e(TAG, "Exception reporting purchase", e)
            SendResult.TRANSIENT_FAILURE
        }
    }

    private fun reportPageView(pageViewEvent: PageViewEvent): SendResult {
        return try {
            val response = TopsortAnalyticsHttpService.service.reportPageView(pageViewEvent)
            toSendResult(response.code, response.message, "pageview")
        } catch (e: Exception) {
            Log.e(TAG, "Exception reporting pageview", e)
            SendResult.TRANSIENT_FAILURE
        }
    }

    private fun reportRender(renderEvent: RenderEvent): SendResult {
        return try {
            val response = TopsortAnalyticsHttpService.service.reportRender(renderEvent)
            toSendResult(response.code, response.message, "render")
        } catch (e: Exception) {
            Log.e(TAG, "Exception reporting render", e)
            SendResult.TRANSIENT_FAILURE
        }
    }

    @Suppress("detekt:MagicNumber")
    private fun toSendResult(code: Int, message: String, eventType: String): SendResult {
        return when {
            code in 200..299 -> SendResult.SUCCESS
            // 401 and 403 reject the API key, not the body. The same record goes through once
            // setup() installs a valid key, so discarding it would turn a key problem into lost
            // billable events.
            code == 401 || code == 403 -> {
                Log.e(
                    TAG,
                    "API key rejected reporting $eventType: $code $message. " +
                        "Event kept; check the token passed to Analytics.setup()",
                )
                SendResult.AUTH_FAILURE
            }
            // 429 and 408 say nothing about the body - the API is asking for the same request
            // later. Discarding either deletes a billable event because the server was busy.
            code in 400..499 && code != 408 && code != 429 -> {
                Log.e(TAG, "Permanent failure reporting $eventType: $code $message")
                SendResult.PERMANENT_FAILURE
            }
            else -> {
                Log.e(TAG, "Transient failure reporting $eventType: $code $message")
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

        /**
         * Unique work name for a single cached record. One name per record keeps enqueueing
         * idempotent and keeps one event's failure from touching any other.
         */
        fun workNameFor(recordId: Long): String = "$EMITTER_WORK_NAME-$recordId"

        /**
         * The single entry point for scheduling a record's delivery. Both the report path and the
         * recovery sweep route through here, which is what makes KEEP meaningful: two schedulers
         * naming the same work for the same record collapse to one unit rather than delivering
         * twice, and the events API does not de-duplicate on event id.
         *
         * Nothing here decides whether an event is too old to send. That depends on the
         * marketplace's attribution window and the campaign's charge type - a CPM impression is
         * billable long after it can attribute - and both live server-side. The client's only
         * bound is how much it can hold, which Cache enforces by capacity.
         */
        fun enqueue(
            workManager: WorkManager,
            recordId: Long,
            eventType: EventType,
        ) {
            val data = Data.Builder()
                .putLong(EXTRA_RECORD_ID, recordId)
                .putInt(EXTRA_EVENT_TYPE, eventType.ordinal)
                .build()

            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(false)
                .setRequiresDeviceIdle(false)
                .build()

            val request = OneTimeWorkRequestBuilder<EventEmitterWorker>()
                .setInputData(data)
                .setConstraints(constraints)
                // Tagged so all event work stays queryable as a group, independently of how it is
                // scheduled. This is now the only way to find the population - the unique-work name
                // no longer identifies it - so it is load-bearing for diagnostics, not scaffolding.
                .addTag(EMITTER_WORK_NAME)
                .build()

            // One unique work name per record, rather than one shared chain for every event. A
            // chain couples unrelated events: work appended after a terminal failure is itself
            // cancelled, so a single 4xx used to silence an install permanently, and one event in
            // retry backoff held up everything behind it. KEEP makes re-enqueueing a record that
            // already has work pending a no-op, so the record keeps one owner.
            workManager.enqueueUniqueWork(
                workNameFor(recordId),
                ExistingWorkPolicy.KEEP,
                request,
            )
        }
    }
}
