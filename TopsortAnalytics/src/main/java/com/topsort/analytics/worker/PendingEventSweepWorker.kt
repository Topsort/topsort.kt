package com.topsort.analytics.worker

import android.content.Context
import android.util.Log
import androidx.work.Worker
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.topsort.analytics.Cache
import com.topsort.analytics.CacheUnreadableException
import com.topsort.analytics.EMITTER_WORK_NAME

/**
 * Recovers events that were cached but never delivered.
 *
 * This runs the sweep off the caller's thread. It used to happen inline in [Analytics.setup], which
 * integrators are told to call from their Application class: reading the cache decrypts every
 * record and pruning the ones nothing can ever send writes synchronously, so a device with a large stranded backlog
 * risked an ANR at startup - and the backlog is largest on exactly the installs the sweep exists
 * for.
 */
internal class PendingEventSweepWorker(
    context: Context,
    params: WorkerParameters,
) : Worker(context, params) {

    init {
        Cache.initialize(context)
    }

    @Suppress("TooGenericExceptionCaught")
    override fun doWork(): Result {
        // Resolved here rather than read from Analytics: that field is only set by setup(), and
        // WorkManager can run this worker in a process where setup() has not been called. The
        // sweep deletes records, so it must never run on a path that cannot also deliver them.
        val workManager = try {
            WorkManager.getInstance(applicationContext)
        } catch (e: Exception) {
            Log.e(TAG, "WorkManager unavailable; leaving the cache untouched", e)
            return Result.retry()
        }

        return if (sweep(workManager)) Result.success() else Result.retry()
    }

    /**
     * Enqueues delivery when anything is still cached, so a stranded backlog gets another chance.
     * False when the cache could not be read, so the caller retries instead of treating that as empty.
     *
     * Nothing client-side decides what is too old to send. Cache bounds the backlog by count, not
     * age. KEEP makes the enqueue a no-op when delivery is already pending, so the records keep
     * one owner.
     */
    private fun sweep(workManager: WorkManager): Boolean {
        // Installs upgrading from a version that enqueued onto one shared chain still have work
        // pending under the bare WORK_NAME. KEEP cannot see it - that is a different unique name -
        // so without this a record would have two owners: the surviving chain unit and the batch
        // enqueued below. Both can read the record before either deletes it, and the events API
        // does not de-duplicate: that is a duplicate counted event, and for CPM campaigns a billed
        // one.
        //
        // Targets only the legacy chain. Note WORK_NAME is also the TAG on the delivery unit, so
        // cancelAllWorkByTag(WORK_NAME) would cancel delivery itself - cancelling by unique name is
        // what makes this safe. Idempotent, so it stays after the migration window.
        workManager.cancelUniqueWork(EMITTER_WORK_NAME)

        // Read the cache here rather than leave it to delivery, which waits for a network:
        // pendingRecords is also where the capacity bound is enforced and unreadable records are
        // pruned, and the backlog grows fastest while offline or while the token is rejected.
        val pending = try {
            Cache.pendingRecords(MAX_PARSED_PER_SWEEP)
        } catch (e: CacheUnreadableException) {
            Log.e(TAG, "Could not read the cache", e)
            return false
        }
        if (pending.isEmpty()) return true

        Log.i(TAG, "Undelivered events are cached; enqueueing delivery")
        EventEmitterWorker.enqueue(workManager)
        return true
    }

    companion object {
        private const val TAG = "TopsortSweepWorker"

        /** Upper bound on how many cached records one sweep parses, and so can prune. */
        private const val MAX_PARSED_PER_SWEEP = 100
    }
}
