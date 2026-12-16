package com.topsort.analytics

import com.topsort.analytics.model.EventType

internal const val PREFERENCES_NAME = "TOPSORT_EVENTS_CACHE"
internal const val ENCRYPTED_PREFERENCES_NAME = "TOPSORT_EVENTS_CACHE_ENCRYPTED"

internal const val KEY_TOKEN = "KEY_TOKEN"
internal const val KEY_REJECTED_TOKEN = "KEY_REJECTED_TOKEN"
internal const val KEY_SESSION_ID = "KEY_SESSION_ID"
internal const val KEY_RECORD = "KEY_RECORD_%d"
internal const val KEY_RECORD_PREFIX = "KEY_RECORD_"
internal const val KEY_RECENT_RECORD_ID = "KEY_RECORD_ID"

/**
 * Ids of cached records, oldest first, so delivery can list them without [android.content.SharedPreferences.getAll].
 * One corrupt value makes `getAll` throw and hides every other record. Absent on installs that have not
 * listed the cache since this key existed: the first read discovers ids from the map and writes it.
 * A failed discovery leaves the key absent, so a later read can still find the older records.
 */
internal const val KEY_CACHED_RECORD_IDS = "KEY_CACHED_RECORD_IDS"

/**
 * Ids stored since the last time [KEY_CACHED_RECORD_IDS] was updated. Short on purpose: a report
 * appends one id here and does not rewrite the full list. The delivery worker merges it.
 */
internal const val KEY_PENDING_RECORD_IDS = "KEY_PENDING_RECORD_IDS"

/** Record ids skipped until an epoch millis, after a batch exhausted its delivery attempts. */
internal const val KEY_DEFERRED_RECORDS = "KEY_DEFERRED_RECORDS"

/**
 * Set when [KEY_PENDING_RECORD_IDS] could not be decrypted. The next read that can enumerate
 * the map rebuilds [KEY_CACHED_RECORD_IDS] from the record bodies and then removes this key.
 * Until then, ids newer than the list are read one key at a time. The list itself stays, so a
 * read that cannot enumerate the map still delivers the ids it already listed.
 */
internal const val KEY_RECOVER_RECORD_IDS = "KEY_RECOVER_RECORD_IDS"

/** Mirrors the top-level key each event model serialises itself under. */
internal val EVENT_TYPE_BY_JSON_KEY = mapOf(
    "impressions" to EventType.Impression,
    "clicks" to EventType.Click,
    "purchases" to EventType.Purchase,
    "pageviews" to EventType.PageView,
    "renders" to EventType.Render,
)

internal const val EMITTER_WORK_NAME = "TopsortAnalyticsReporter"
internal const val EMITTER_BATCH_WORK_NAME = "TopsortAnalyticsReporter-batch"
internal const val EXTRA_RECORD_ID = "EXTRA_RECORD_ID"
internal const val SWEEP_WORK_NAME = "TopsortAnalyticsPendingSweep"
