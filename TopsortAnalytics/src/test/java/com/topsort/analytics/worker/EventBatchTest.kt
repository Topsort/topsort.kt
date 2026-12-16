package com.topsort.analytics.worker

import org.assertj.core.api.Assertions.assertThat
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test

class EventBatchTest {

    private fun record(recordId: Long, key: String, vararg ids: String) =
        BatchedRecord(recordId, key, JSONArray(ids.map { JSONObject().put("id", it) }))

    private fun ids(array: JSONArray) = (0 until array.length()).map { array.getJSONObject(it).getString("id") }

    private fun failure(type: String, vararg indices: Int) =
        EventFailure(type, "bad_request", "placement.position", "min", indices.toList())

    // ==================== packBatches ====================

    @Test
    fun `records of different types share one batch`() {
        val batches = packBatches(listOf(record(1, "impressions", "a"), record(2, "clicks", "b")))

        assertThat(batches).hasSize(1)
        assertThat(batches.single().toJsonObject().keys().asSequence().toSet())
            .containsExactlyInAnyOrder("impressions", "clicks")
    }

    @Test
    fun `a type stops at 50 events and the rest waits for the next batch`() {
        val records = (1L..60L).map { record(it, "impressions", "i$it") } + record(61, "clicks", "c")

        val batches = packBatches(records)

        assertThat(batches.map { it.toJsonObject().getJSONArray("impressions").length() }).containsExactly(50, 10)
        assertThat(batches[0].toJsonObject().has("clicks")).isTrue()
    }

    @Test
    fun `a later record never jumps ahead of an earlier one of the same type`() {
        val big = record(2, "impressions", *Array(10) { "b$it" })
        val records = listOf(record(1, "impressions", *Array(45) { "a$it" }), big, record(3, "impressions", "c"))

        val batches = packBatches(records)

        assertThat(batches.map { it.recordIds }).containsExactly(listOf(1L), listOf(2L, 3L))
    }

    @Test
    fun `a record over the limit on its own goes in a batch by itself`() {
        val batches = packBatches(listOf(record(1, "renders", *Array(51) { "r$it" }), record(2, "renders", "x")))

        assertThat(batches.map { it.recordIds }).containsExactly(listOf(1L), listOf(2L))
    }

    @Test
    fun `a record over the limit does not share its batch with another type`() {
        val batches = packBatches(
            listOf(
                record(1, "renders", *Array(51) { "r$it" }),
                record(2, "clicks", "c"),
            ),
        )

        assertThat(batches.map { it.recordIds }).containsExactly(listOf(1L), listOf(2L))
    }

    @Test
    fun `a record over the limit waits behind a batch that already has events`() {
        val batches = packBatches(
            listOf(
                record(1, "clicks", "c"),
                record(2, "renders", *Array(51) { "r$it" }),
                record(3, "impressions", "i"),
            ),
        )

        assertThat(batches.map { it.recordIds }).containsExactly(listOf(1L, 3L), listOf(2L))
    }

    @Test
    fun `later records of a type stay behind an earlier record over the limit`() {
        val batches = packBatches(
            listOf(
                record(1, "impressions", *Array(40) { "a$it" }),
                record(2, "impressions", *Array(51) { "b$it" }),
                record(3, "impressions", "c"),
            ),
        )

        assertThat(batches.map { it.recordIds }).containsExactly(listOf(1L), listOf(2L), listOf(3L))
    }

    // ==================== parseEventFailures ====================

    @Test
    fun `parses the engine's 400 body`() {
        val body = """
            {"errCode":"bad_request","message":"invalid","failures":[
              {"type":"impressions","errCode":"bad_request","field":"placement.position","rule":"min","eventIndices":[0,3]},
              {"type":"clicks","errCode":"invalid_resolvedBidID","eventIndices":[1]}
            ]}
        """.trimIndent()

        assertThat(parseEventFailures(body)).containsExactly(
            EventFailure("impressions", "bad_request", "placement.position", "min", listOf(0, 3)),
            EventFailure("clicks", "invalid_resolvedBidID", null, null, listOf(1)),
        )
    }

    @Test
    fun `no failures, an empty list, a malformed entry or a non-JSON body give null`() {
        assertThat(parseEventFailures(null)).isNull()
        assertThat(parseEventFailures("""{"errCode":"bad_request"}""")).isNull()
        assertThat(parseEventFailures("""{"errCode":"bad_request","failures":[]}""")).isNull()
        assertThat(parseEventFailures("""{"failures":[{"type":"clicks"}]}""")).isNull()
        assertThat(parseEventFailures("<html>Bad Request</html>")).isNull()
    }

    // ==================== partition ====================

    @Test
    fun `positions count from 0 across the records of each array`() {
        val batch = EventBatch(
            listOf(
                record(1, "impressions", "a", "b"),
                record(2, "clicks", "c"),
                record(3, "impressions", "d"),
            ),
        )

        val partition = batch.partition(listOf(failure("impressions", 2), failure("clicks", 0)))!!

        assertThat(partition.removedRecordIds).containsExactly(2L, 3L)
        assertThat(partition.rewrittenRecords).isEmpty()
        assertThat(partition.rejectedEventCount).isEqualTo(2)
        assertThat(batch.remaining(partition).recordIds).containsExactly(1L)
    }

    @Test
    fun `a record with some events rejected keeps the others`() {
        val batch = EventBatch(listOf(record(1, "impressions", "a", "b", "c")))

        val partition = batch.partition(listOf(failure("impressions", 0, 2)))!!

        assertThat(partition.removedRecordIds).isEmpty()
        assertThat(ids(partition.rewrittenRecords.single().events)).containsExactly("b")
        assertThat(ids(batch.remaining(partition).toJsonObject().getJSONArray("impressions"))).containsExactly("b")
    }

    @Test
    fun `failures that do not describe the body give null`() {
        val batch = EventBatch(listOf(record(1, "impressions", "a")))

        assertThat(batch.partition(listOf(failure("impressions", 1)))).isNull()
        assertThat(batch.partition(listOf(failure("impressions", -1)))).isNull()
        assertThat(batch.partition(listOf(failure("clicks", 0)))).isNull()
        assertThat(batch.partition(listOf(failure("videoEvents", 0)))).isNull()
        assertThat(batch.partition(listOf(failure("impressions")))).isNull()
    }

    @Test
    fun `every event rejected leaves nothing to resend`() {
        val batch = EventBatch(listOf(record(1, "impressions", "a"), record(2, "impressions", "b")))

        val partition = batch.partition(listOf(failure("impressions", 0, 1)))!!

        assertThat(partition.rejectedEventCount).isEqualTo(2)
        assertThat(batch.remaining(partition).records).isEmpty()
    }
}
