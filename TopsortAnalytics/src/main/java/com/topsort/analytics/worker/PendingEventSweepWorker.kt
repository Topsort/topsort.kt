package com.topsort.analytics.worker

import android.content.Context
import android.util.Log
import androidx.work.Worker
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.topsort.analytics.Cache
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

        sweep(workManager)
        return Result.success()
    }

    /**
     * Re-enqueues undelivered records so a stranded backlog gets another chance at delivery.
     *
     * It re-enqueues every record it reads. Nothing client-side decides what is too old to send -
     * Cache bounds the backlog by count, not age - and this worker does not judge what is already
     * in flight either: it cannot tell "stranded for a week" from "reported a moment ago and
     * already enqueued", because asking WorkManager whether a record has live work blocks on the
     * executor this worker is running on. KEEP makes the re-enqueue a no-op for any record that
     * already has work pending, so the record keeps one owner.
     */
    private fun sweep(workManager: WorkManager) {
        // Installs upgrading from a version that enqueued onto one shared chain still have work
        // pending under the bare WORK_NAME. KEEP cannot see it - that is a different unique name
        // from the per-record WORK_NAME-<id> - so without this a record would have two owners: the
        // surviving chain unit and the one enqueued below. Per-record units run in parallel, so
        // both can read the record before either deletes it, and the events API does not
        // de-duplicate: that is a duplicate counted event, and for CPM campaigns a billed one.
        //
        // Targets only the legacy chain. Note WORK_NAME is also the TAG on every per-record unit,
        // so cancelAllWorkByTag(WORK_NAME) would destroy the entire pending queue - cancelling by
        // unique name is what makes this safe. Idempotent, so it stays after the migration window.
        workManager.cancelUniqueWork(EMITTER_WORK_NAME)

        // Read the cache even when the token was rejected: pendingRecords is also where the
        // capacity bound is enforced, and a revoked key is exactly when the backlog grows.
        val candidates = Cache.pendingRecords(MAX_RESEND_PER_SWEEP).let {
            if (Cache.isTokenRejected()) {
                // The backlog would most likely get the same 401 again, so send only the oldest
                // record. Without that probe nothing could ever clear the mark, and a 401 for a key
                // that still works would silence an install that keeps passing the same key.
                Log.i(TAG, "Token was rejected by the events API; resending one event as a probe")
                it.take(1)
            } else {
                it
            }
        }
        if (candidates.isEmpty()) return

        Log.i(TAG, "Re-enqueueing ${candidates.size} undelivered cached event(s)")
        candidates.forEach {
            EventEmitterWorker.enqueue(workManager, it.recordId, it.eventType)
        }
    }

    companion object {
        private const val TAG = "TopsortSweepWorker"

        /** Upper bound on how many cached records one sweep reads and re-enqueues. */
        private const val MAX_RESEND_PER_SWEEP = 100
    }
}
