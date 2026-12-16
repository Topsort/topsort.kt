package com.topsort.analytics.worker

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** The API rejects a request whose array of any one event type holds more than this. */
internal const val MAX_EVENTS_PER_TYPE = 50

/** The events of one cached record, under the request array they belong to, such as `impressions`. */
internal class BatchedRecord(
    val recordId: Long,
    val arrayKey: String,
    val events: JSONArray,
)

/**
 * Records sent together in one request. Each record's events are appended to its array in record
 * order, which is what lets a position in a 400 be traced back to a record.
 */
internal class EventBatch(val records: List<BatchedRecord>) {

    val recordIds: List<Long> get() = records.map { it.recordId }

    val eventCount: Int get() = records.sumOf { it.events.length() }

    fun toJsonObject(): JSONObject {
        val body = JSONObject()
        records.forEach { record ->
            val array = body.optJSONArray(record.arrayKey) ?: JSONArray().also { body.put(record.arrayKey, it) }
            for (i in 0 until record.events.length()) array.put(record.events.get(i))
        }
        return body
    }

    /**
     * Splits the batch by the positions [failures] reject, counting from 0 within each array. Null
     * when the failures do not describe this body: a position outside its array, an array the
     * batch does not hold, or nothing rejected at all. The caller then treats the whole batch as
     * rejected, as it would a 400 without failures.
     */
    fun partition(failures: List<EventFailure>): BatchPartition? {
        val rejected = failures.groupBy { it.type }.mapValues { (_, f) -> f.flatMap { it.eventIndices }.toSet() }
        val sizes = records.groupBy { it.arrayKey }.mapValues { (_, r) -> r.sumOf { it.events.length() } }
        val describesBody = rejected.all { (type, indices) ->
            val size = sizes[type] ?: return null
            indices.all { it in 0 until size }
        }
        if (!describesBody) return null

        val removed = mutableListOf<Long>()
        val rewritten = mutableListOf<BatchedRecord>()
        var rejectedCount = 0
        val offsets = mutableMapOf<String, Int>()
        records.forEach { record ->
            val offset = offsets.getOrDefault(record.arrayKey, 0)
            val length = record.events.length()
            offsets[record.arrayKey] = offset + length
            val positions = rejected[record.arrayKey].orEmpty()
            val kept = JSONArray()
            for (i in 0 until length) {
                if (offset + i in positions) rejectedCount++ else kept.put(record.events.get(i))
            }
            when {
                kept.length() == 0 -> removed += record.recordId
                kept.length() < length -> rewritten += BatchedRecord(record.recordId, record.arrayKey, kept)
            }
        }
        return if (rejectedCount == 0) null else BatchPartition(removed, rewritten, rejectedCount)
    }

    /** What is left of this batch once [partition] is taken out of it. */
    fun remaining(partition: BatchPartition): EventBatch {
        val rewritten = partition.rewrittenRecords.associateBy { it.recordId }
        return EventBatch(
            records
                .filter { it.recordId !in partition.removedRecordIds }
                .map { rewritten[it.recordId] ?: it },
        )
    }
}

/**
 * What a 400 rejected in a batch: records with every event rejected, records left with only the
 * events that were not, and how many events that is in total.
 */
internal class BatchPartition(
    val removedRecordIds: List<Long>,
    val rewrittenRecords: List<BatchedRecord>,
    val rejectedEventCount: Int,
)

/** One reason `/v2/events` rejected events, with the position of each event in its request array. */
internal data class EventFailure(
    val type: String,
    val errCode: String,
    val field: String?,
    val rule: String?,
    val eventIndices: List<Int>,
)

/**
 * The `failures` a `/v2/events` 400 lists, or null when [body] has none or any entry is malformed.
 * A failure this SDK cannot read could hide a rejected event, so one bad entry voids them all.
 */
internal fun parseEventFailures(body: String?): List<EventFailure>? {
    if (body.isNullOrBlank()) return null
    return try {
        val array = JSONObject(body).optJSONArray("failures") ?: return null
        (0 until array.length()).map { i ->
            val failure = array.getJSONObject(i)
            val indices = failure.getJSONArray("eventIndices")
            EventFailure(
                type = failure.getString("type"),
                errCode = failure.optString("errCode"),
                field = failure.optString("field").ifEmpty { null },
                rule = failure.optString("rule").ifEmpty { null },
                eventIndices = (0 until indices.length()).map { indices.getInt(it) },
            )
        }.ifEmpty { null }
    } catch (e: JSONException) {
        null
    }
}

/**
 * Packs [records], oldest first, into batches of at most [MAX_EVENTS_PER_TYPE] events per array.
 * A record that does not fit waits for a later batch, so records of one type keep their order. A
 * record that holds more than the limit on its own is the only record in its batch. The API rejects
 * that array with a 400 that names no event, and any other record in the request would be discarded
 * with it.
 */
internal fun packBatches(records: List<BatchedRecord>): List<EventBatch> {
    val batches = mutableListOf<EventBatch>()
    var remaining = records
    while (remaining.isNotEmpty()) {
        val counts = mutableMapOf<String, Int>()
        val full = mutableSetOf<String>()
        var closed = false
        val (taken, left) = remaining.partition { record ->
            if (closed) return@partition false
            val length = record.events.length()
            val oversized = length > MAX_EVENTS_PER_TYPE
            val count = counts.getOrDefault(record.arrayKey, 0)
            val fits = if (oversized) {
                counts.isEmpty()
            } else {
                record.arrayKey !in full && (count == 0 || count + length <= MAX_EVENTS_PER_TYPE)
            }
            if (fits) {
                counts[record.arrayKey] = count + length
                if (oversized) closed = true
            } else {
                full += record.arrayKey
            }
            fits
        }
        batches += EventBatch(taken)
        remaining = left
    }
    return batches
}
