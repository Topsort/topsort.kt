package com.topsort.analytics

import android.content.SharedPreferences
import android.util.Log

/**
 * Ids stored after the id list was last written. Each record key is read on its own, never via
 * the preferences map: one body that will not decrypt makes that map throw on every read, and
 * these ids are not on the list, so nothing else would ever open them.
 *
 * The walk stops at the first absent key. A deleted record is a hole, and the counter keeps
 * growing past deletions, so continuing would scan the whole history of the install. It also
 * stops at [floor], the highest id already on the list, and after [limit] reads.
 */
internal fun probeUnmergedRecordIds(
    preferences: SharedPreferences,
    recent: Long,
    floor: Long,
    limit: Int,
    recordKey: (Long) -> String,
    consumeCorruptForTest: (Long) -> Boolean,
): TailProbe {
    if (recent <= 0L) return TailProbe(emptyList(), emptyList())
    val found = mutableListOf<Long>()
    val corrupt = mutableListOf<Long>()
    var scanned = 0
    var id = recent
    while (id > floor && scanned < limit) {
        scanned++
        when (readTailRecord(preferences, recordKey(id), id, consumeCorruptForTest)) {
            TailRecord.Missing -> break
            TailRecord.Corrupt -> corrupt += id
            TailRecord.Present -> found += id
        }
        id--
    }
    return TailProbe(found, corrupt)
}

/** Reads the tail and discards bodies that will not decrypt, so a later enumeration can succeed. */
internal fun readableUnmergedIds(
    preferences: SharedPreferences,
    recent: Long,
    floor: Long,
    limit: Int,
    recordKey: (Long) -> String,
    consumeCorruptForTest: (Long) -> Boolean,
    discardCorrupt: (List<Long>) -> Unit,
): List<Long>? {
    val probed = probeUnmergedRecordIds(preferences, recent, floor, limit, recordKey, consumeCorruptForTest)
    if (probed.corrupt.isNotEmpty()) discardCorrupt(probed.corrupt)
    return probed.found.ifEmpty { null }
}

internal fun persistedRecentRecordId(preferences: SharedPreferences, fallback: Long): Long {
    return try {
        preferences.getLong(KEY_RECENT_RECORD_ID, fallback)
    } catch (e: Exception) {
        Log.e(TAG, "Could not read $KEY_RECENT_RECORD_ID", e)
        fallback
    }
}

internal data class TailProbe(val found: List<Long>, val corrupt: List<Long>)

private const val TAG = "TopsortAnalytics"

private enum class TailRecord { Missing, Corrupt, Present }

/** [consumeCorruptForTest] is one-shot, so a discarded id is not corrupt on the next read. */
private fun readTailRecord(
    preferences: SharedPreferences,
    key: String,
    recordId: Long,
    consumeCorruptForTest: (Long) -> Boolean,
): TailRecord {
    if (consumeCorruptForTest(recordId)) return TailRecord.Corrupt
    return try {
        if (preferences.getString(key, null) == null) TailRecord.Missing else TailRecord.Present
    } catch (e: Exception) {
        Log.e(TAG, "Cached record $recordId cannot be read", e)
        TailRecord.Corrupt
    }
}
