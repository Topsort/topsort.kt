package com.topsort.analytics.worker

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.Configuration
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.topsort.analytics.Analytics
import com.topsort.analytics.Cache
import com.topsort.analytics.DiscardReason
import com.topsort.analytics.EventPipelineHarness
import com.topsort.analytics.EXTRA_RECORD_ID
import com.topsort.analytics.EventDiscardListener
import com.topsort.analytics.KEY_CACHED_RECORD_IDS
import com.topsort.analytics.KEY_DEFERRED_RECORDS
import com.topsort.analytics.KEY_PENDING_RECORD_IDS
import com.topsort.analytics.KEY_TOKEN
import com.topsort.analytics.PREFERENCES_NAME
import com.topsort.analytics.UserIdentity
import com.topsort.analytics.core.HttpResponse
import com.topsort.analytics.getImpressionPromoted
import com.topsort.analytics.getTestClickEvent
import com.topsort.analytics.getTestImpressionEvent
import com.topsort.analytics.getTestPageViewEvent
import com.topsort.analytics.getTestPurchaseEvent
import com.topsort.analytics.getTestRenderEvent
import com.topsort.analytics.model.Event
import com.topsort.analytics.model.ImpressionEvent
import com.topsort.analytics.service.TopsortAnalyticsHttpService
import org.assertj.core.api.Assertions.assertThat
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EventEmitterWorkerTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var mockService: MockAnalyticsService
    private val discards = mutableListOf<Pair<DiscardReason, Int>>()

    @Before
    fun setup() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
        Cache.setup(context, UserIdentity.of("test-user"), "test-token")
        Cache.clearForTests()
        Cache.setup(context, UserIdentity.of("test-user"), "test-token")
        mockService = MockAnalyticsService()
        TopsortAnalyticsHttpService.setMockService(mockService)
        Analytics.eventDiscardListener = EventDiscardListener { reason, count -> discards += reason to count }
    }

    @After
    fun teardown() {
        Analytics.eventDiscardListener = null
        TopsortAnalyticsHttpService.resetToDefaultService()
        // The 5xx and exception tests deliberately leave records cached - that is the assertion.
        // Without this the class finishes having written undelivered records and an advanced id
        // counter into the real store, and the next class either happens to clear it or not.
        Cache.clearForTests()
    }

    // ==================== Batching ====================

    @Test
    fun an_empty_cache_sends_nothing() {
        assertThat(buildWorker().doWork()).isEqualTo(ListenableWorker.Result.success())
        assertThat(mockService.sent).isEmpty()
    }

    @Test
    fun every_event_type_goes_out_in_one_request_and_is_deleted() {
        Cache.storeImpression(getTestImpressionEvent())
        Cache.storeClick(getTestClickEvent())
        Cache.storePurchase(getTestPurchaseEvent())
        Cache.storePageView(getTestPageViewEvent())
        Cache.storeRender(getTestRenderEvent())

        val result = buildWorker().doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        assertThat(mockService.sent).hasSize(1)
        assertThat(mockService.sent.single().keys().asSequence().toSet())
            .containsExactlyInAnyOrder("impressions", "clicks", "purchases", "pageviews", "renders")
        assertThat(Cache.cachedRecordIds()).isEmpty()
        assertThat(discards).isEmpty()
    }

    @Test
    fun a_type_past_50_events_is_split_across_requests_in_order() {
        val stored = (1..60).map { getTestImpressionEvent().also(Cache::storeImpression).impressions.single().id }

        buildWorker().doWork()

        assertThat(mockService.sent.map { it.getJSONArray("impressions").length() }).containsExactly(50, 10)
        assertThat(sentImpressionIds()).containsExactlyElementsOf(stored)
        assertThat(Cache.cachedRecordIds()).isEmpty()
    }

    @Test
    fun a_unit_enqueued_per_record_by_an_earlier_version_sends_nothing_itself() {
        Cache.storeImpression(getTestImpressionEvent())
        val legacy = Data.Builder().putLong(EXTRA_RECORD_ID, 1).putInt("EXTRA_EVENT_TYPE", 0).build()

        val result = buildWorker(legacy).doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        assertThat(mockService.sent).isEmpty()
        assertThat(Cache.cachedRecordIds()).hasSize(1)
    }

    // ==================== Rejections ====================

    @Test
    fun a_4xx_that_names_no_event_is_resent_per_record_and_only_a_lone_failure_is_discarded() {
        Cache.storeImpression(ImpressionEvent(impressions = listOf(getImpressionPromoted(), getImpressionPromoted())))
        Cache.storeClick(getTestClickEvent())
        mockService.script(400)
        mockService.script(400)

        val result = buildWorker().doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        assertThat(mockService.sent).hasSize(3)
        assertThat(mockService.sent[1].getJSONArray("impressions").length()).isEqualTo(2)
        assertThat(mockService.sent[2].has("clicks")).isTrue()
        assertThat(Cache.cachedRecordIds()).isEmpty()
        assertThat(discards).containsExactly(DiscardReason.PERMANENTLY_REJECTED to 2)
    }

    @Test
    fun a_4xx_that_names_no_event_discards_a_single_record() {
        Cache.storeClick(getTestClickEvent())
        mockService.script(400)

        val result = buildWorker().doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        assertThat(mockService.sent).hasSize(1)
        assertThat(Cache.cachedRecordIds()).isEmpty()
        assertThat(discards).containsExactly(DiscardReason.PERMANENTLY_REJECTED to 1)
    }

    @Test
    fun a_400_that_lists_failures_discards_only_those_and_resends_the_rest() {
        Cache.storeImpression(getTestImpressionEvent())
        Cache.storeImpression(getTestImpressionEvent())
        Cache.storeClick(getTestClickEvent())
        mockService.script(400, failures("impressions" to listOf(1)))

        val result = buildWorker().doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        assertThat(mockService.sent).hasSize(2)
        val resent = mockService.sent[1]
        assertThat(resent.getJSONArray("impressions").length()).isEqualTo(1)
        assertThat(resent.getJSONArray("impressions").getJSONObject(0).getString("id"))
            .isEqualTo(mockService.sent[0].getJSONArray("impressions").getJSONObject(0).getString("id"))
        assertThat(resent.has("clicks")).isTrue()
        assertThat(Cache.cachedRecordIds()).isEmpty()
        assertThat(discards).containsExactly(DiscardReason.PERMANENTLY_REJECTED to 1)
    }

    @Test
    fun a_record_with_some_events_rejected_keeps_the_others() {
        Cache.storeImpression(
            ImpressionEvent(impressions = listOf(getImpressionPromoted(), getImpressionPromoted(), getImpressionPromoted())),
        )
        mockService.script(400, failures("impressions" to listOf(0, 2)))
        mockService.script(503)

        val result = buildWorker().doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.retry())
        val kept = Cache.readImpression(Cache.cachedRecordIds().single())!!.impressions
        assertThat(kept.map { it.id })
            .containsExactly(mockService.sent[0].getJSONArray("impressions").getJSONObject(1).getString("id"))
        assertThat(discards).containsExactly(DiscardReason.PERMANENTLY_REJECTED to 2)
    }

    @Test
    fun a_resend_rejected_again_discards_again_until_it_goes_through() {
        repeat(3) { Cache.storeImpression(getTestImpressionEvent()) }
        mockService.script(400, failures("impressions" to listOf(0)))
        mockService.script(400, failures("impressions" to listOf(1)))

        buildWorker().doWork()

        assertThat(mockService.sent.map { it.getJSONArray("impressions").length() }).containsExactly(3, 2, 1)
        assertThat(Cache.cachedRecordIds()).isEmpty()
        assertThat(discards).containsExactly(
            DiscardReason.PERMANENTLY_REJECTED to 1,
            DiscardReason.PERMANENTLY_REJECTED to 1,
        )
    }

    @Test
    fun failures_that_do_not_describe_the_body_are_resent_per_record() {
        Cache.storeImpression(getTestImpressionEvent())
        Cache.storeImpression(getTestImpressionEvent())
        mockService.script(400, failures("impressions" to listOf(5)))

        buildWorker().doWork()

        assertThat(mockService.sent).hasSize(3)
        assertThat(Cache.cachedRecordIds()).isEmpty()
        assertThat(discards).isEmpty()
    }

    @Test
    fun a_throwing_listener_does_not_stop_the_discard() {
        Analytics.eventDiscardListener = EventDiscardListener { _, _ -> error("host bug") }
        Cache.storeImpression(getTestImpressionEvent())
        mockService.script(400)

        val result = buildWorker().doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        assertThat(Cache.cachedRecordIds()).isEmpty()
    }

    // ==================== Transient failures ====================

    @Test
    fun a_5xx_retries_and_keeps_the_batch() = assertRetriesAndKeeps(500)

    @Test
    fun a_429_retries_and_keeps_the_batch() = assertRetriesAndKeeps(429)

    @Test
    fun a_408_retries_and_keeps_the_batch() = assertRetriesAndKeeps(408)

    @Test
    fun a_5xx_on_the_last_attempt_defers_the_batch_and_sends_what_follows() {
        Cache.storeImpression(ImpressionEvent(impressions = List(51) { getImpressionPromoted() }))
        Cache.storeClick(getTestClickEvent())
        mockService.script(500)

        assertThat(buildWorker(attempt = 4).doWork()).isEqualTo(ListenableWorker.Result.success())
        assertThat(mockService.sent).hasSize(2)
        assertThat(mockService.sent[1].has("clicks")).isTrue()
        assertThat(Cache.cachedRecordIds()).hasSize(1)
        assertThat(discards).isEmpty()

        mockService.sent.clear()
        assertThat(buildWorker().doWork()).isEqualTo(ListenableWorker.Result.success())
        assertThat(mockService.sent).isEmpty()

        Cache.expireDeferredForTest()
        assertThat(buildWorker().doWork()).isEqualTo(ListenableWorker.Result.success())
        assertThat(mockService.sent).hasSize(1)
        assertThat(Cache.cachedRecordIds()).isEmpty()
    }

    @Test
    fun an_exception_on_the_last_attempt_defers_the_batch() {
        Cache.storeImpression(getTestImpressionEvent())
        mockService.shouldThrowException = true

        assertThat(buildWorker(attempt = 4).doWork()).isEqualTo(ListenableWorker.Result.success())
        assertThat(Cache.cachedRecordIds()).hasSize(1)
        assertThat(discards).isEmpty()

        mockService.shouldThrowException = false
        assertThat(buildWorker().doWork()).isEqualTo(ListenableWorker.Result.success())
        assertThat(mockService.sent).isEmpty()
    }

    @Test
    fun a_failed_enumeration_retries_instead_of_reporting_an_empty_cache() {
        Cache.failEnumerationForTest = true

        assertThat(buildWorker().doWork()).isEqualTo(ListenableWorker.Result.retry())
        assertThat(mockService.sent).isEmpty()
    }

    @Test
    fun an_event_stored_after_an_unreadable_enumeration_is_still_sent() {
        Cache.failEnumerationForTest = true
        assertThat(buildWorker().doWork()).isEqualTo(ListenableWorker.Result.retry())

        Cache.storeImpression(getTestImpressionEvent())
        Cache.failEnumerationForTest = true

        assertThat(buildWorker().doWork()).isEqualTo(ListenableWorker.Result.success())
        assertThat(mockService.sent).hasSize(1)
        assertThat(Cache.cachedRecordIds()).isEmpty()
    }

    @Test
    fun a_failed_enumeration_does_not_publish_a_partial_index() {
        EventPipelineHarness.plantRawRecord(
            recordId = 50,
            json = getTestImpressionEvent().toJsonObject().toString(),
            adopt = false,
        )
        Cache.failEnumerationForTest = true
        Cache.storeClick(getTestClickEvent())

        // The worker reads again after the click goes out. Discovery works on that pass, so the
        // record that was already on disk goes out in the same run. A list published by the
        // failed read would hide it, and this run would send only the click.
        assertThat(buildWorker().doWork()).isEqualTo(ListenableWorker.Result.success())
        assertThat(mockService.sent).hasSize(2)
        assertThat(mockService.sent[0].has("clicks")).isTrue()
        assertThat(mockService.sent[0].has("impressions")).isFalse()
        assertThat(mockService.sent[1].has("impressions")).isTrue()
        assertThat(Cache.cachedRecordIds()).isEmpty()
    }

    @Test
    fun a_report_appends_a_pending_id_without_rewriting_the_index() {
        Cache.storeImpression(getTestImpressionEvent())
        assertThat(Cache.cachedRecordIds()).hasSize(1)
        val index = Cache.persistedRecordIndexForTest()

        Cache.storeClick(getTestClickEvent())

        assertThat(Cache.persistedRecordIndexForTest()).isEqualTo(index)
        assertThat(Cache.cachedRecordIds()).hasSize(2)
    }

    @Test
    fun migration_drops_a_copied_id_list_so_every_record_is_listed() {
        val kept = Cache.storeClick(getTestClickEvent())
        assertThat(Cache.cachedRecordIds()).containsExactly(kept)
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TOKEN, "plaintext-token")
            .putString("KEY_RECORD_4242", "{}")
            .putString(KEY_CACHED_RECORD_IDS, "4242")
            .commit()

        Cache.remigratePlaintextForTest()

        assertThat(Cache.persistedRecordIndexForTest()).isNull()
        assertThat(Cache.cachedRecordIds()).containsExactly(kept, 4242L)
    }

    @Test
    fun an_unreadable_pending_list_does_not_hide_unmerged_records() {
        val click = Cache.storeClick(getTestClickEvent())
        assertThat(Cache.cachedRecordIds()).containsExactly(click)
        Cache.storeImpression(getTestImpressionEvent())
        Cache.resetPendingHydrationForTest()
        Cache.unreadableMetadataKeysForTest += KEY_PENDING_RECORD_IDS

        assertThat(buildWorker().doWork()).isEqualTo(ListenableWorker.Result.success())
        assertThat(sentEventCount("clicks")).isEqualTo(1)
        assertThat(sentEventCount("impressions")).isEqualTo(1)
        assertThat(discards).isEmpty()
        assertThat(Cache.cachedRecordIds()).isEmpty()
    }

    @Test
    fun an_unreadable_pending_list_is_recovered_after_the_process_dies() {
        val click = Cache.storeClick(getTestClickEvent())
        assertThat(Cache.cachedRecordIds()).containsExactly(click)
        Cache.storeImpression(getTestImpressionEvent())
        Cache.resetPendingHydrationForTest()
        Cache.unreadableMetadataKeysForTest += KEY_PENDING_RECORD_IDS

        // The report that first reads the corrupt value replaces it. The process then dies
        // before delivery, which drops the in-memory recovery flag. The id list stays, and the
        // recovery mark is what makes the next launch rebuild it and send the impression.
        val index = Cache.persistedRecordIndexForTest()
        Cache.storeClick(getTestClickEvent())
        assertThat(Cache.persistedRecordIndexForTest()).isEqualTo(index)
        Cache.resetPendingHydrationForTest()

        assertThat(buildWorker().doWork()).isEqualTo(ListenableWorker.Result.success())
        assertThat(sentEventCount("clicks")).isEqualTo(2)
        assertThat(sentEventCount("impressions")).isEqualTo(1)
        assertThat(discards).isEmpty()
        assertThat(Cache.cachedRecordIds()).isEmpty()
    }

    @Test
    fun an_unreadable_pending_list_keeps_listed_records_when_discovery_fails() {
        val click = Cache.storeClick(getTestClickEvent())
        assertThat(Cache.cachedRecordIds()).containsExactly(click)
        Cache.storeImpression(getTestImpressionEvent())
        Cache.resetPendingHydrationForTest()
        Cache.unreadableMetadataKeysForTest += KEY_PENDING_RECORD_IDS
        Cache.blockEnumerationForTest = true

        // Enumeration cannot see the impression. It is newer than the list, so the tail read
        // finds it one key at a time, and the click already on the list is sent too.
        assertThat(buildWorker().doWork()).isEqualTo(ListenableWorker.Result.success())
        assertThat(sentEventCount("clicks")).isEqualTo(1)
        assertThat(sentEventCount("impressions")).isEqualTo(1)
        assertThat(discards).isEmpty()
        assertThat(Cache.cachedRecordIds()).isEmpty()
    }

    @Test
    fun a_corrupt_unmerged_body_does_not_hide_the_records_stored_with_it() {
        val click = Cache.storeClick(getTestClickEvent())
        assertThat(Cache.cachedRecordIds()).containsExactly(click)
        val impression = Cache.storeImpression(getTestImpressionEvent())
        Cache.storeClick(getTestClickEvent())
        Cache.resetPendingHydrationForTest()
        Cache.unreadableMetadataKeysForTest += KEY_PENDING_RECORD_IDS
        Cache.unreadableRecordsForTest += impression
        Cache.blockEnumerationForTest = true

        assertThat(buildWorker().doWork()).isEqualTo(ListenableWorker.Result.success())
        assertThat(sentEventCount("clicks")).isEqualTo(2)
        assertThat(sentEventCount("impressions")).isEqualTo(0)
        assertThat(discards).containsExactly(DiscardReason.UNKNOWN_EVENT_TYPE to 1)
        assertThat(Cache.cachedRecordIds()).isEmpty()
    }

    @Test
    fun an_unreadable_id_list_is_rebuilt_and_the_record_is_sent() {
        Cache.storeImpression(getTestImpressionEvent())
        assertThat(Cache.cachedRecordIds()).hasSize(1)
        Cache.unreadableMetadataKeysForTest += KEY_CACHED_RECORD_IDS

        assertThat(buildWorker().doWork()).isEqualTo(ListenableWorker.Result.success())
        assertThat(mockService.sent.single().has("impressions")).isTrue()
        assertThat(discards).isEmpty()
        assertThat(Cache.cachedRecordIds()).isEmpty()
    }

    @Test
    fun an_unreadable_defer_set_does_not_stop_delivery() {
        Cache.storeImpression(getTestImpressionEvent())
        Cache.unreadableMetadataKeysForTest += KEY_DEFERRED_RECORDS

        assertThat(buildWorker().doWork()).isEqualTo(ListenableWorker.Result.success())
        assertThat(mockService.sent.single().has("impressions")).isTrue()
        assertThat(discards).isEmpty()
    }

    @Test
    fun a_listed_id_with_no_body_is_not_reported_as_discarded() {
        val id = Cache.storeClick(getTestClickEvent())
        assertThat(Cache.cachedRecordIds()).containsExactly(id)
        Cache.eraseRecordBodyForTest(id)

        assertThat(buildWorker().doWork()).isEqualTo(ListenableWorker.Result.success())
        assertThat(mockService.sent).isEmpty()
        assertThat(discards).isEmpty()
        assertThat(Cache.cachedRecordIds()).isEmpty()
    }

    @Test
    fun one_unreadable_record_does_not_stop_the_others() {
        val bad = Cache.storeImpression(getTestImpressionEvent())
        Cache.storeClick(getTestClickEvent())
        Cache.unreadableRecordsForTest += bad

        assertThat(buildWorker().doWork()).isEqualTo(ListenableWorker.Result.success())
        assertThat(mockService.sent.single().has("clicks")).isTrue()
        assertThat(mockService.sent.single().has("impressions")).isFalse()
        assertThat(Cache.cachedRecordIds()).isEmpty()
        assertThat(discards).containsExactly(DiscardReason.UNKNOWN_EVENT_TYPE to 1)
    }

    @Test
    fun a_record_that_throws_while_parsing_is_discarded_and_the_rest_is_sent() {
        EventPipelineHarness.plantRawRecord(
            recordId = 701,
            json = """
                {"impressions":[{"id":"x","occurredAt":"2026-08-20T10:00:00.000Z","opaqueUserId":"u",
                "entity":{"id":"p","type":"banner"},"placement":{"path":"/"}}]}
            """.trimIndent(),
        )
        Cache.storeClick(getTestClickEvent())

        assertThat(buildWorker().doWork()).isEqualTo(ListenableWorker.Result.success())
        assertThat(mockService.sent.single().has("clicks")).isTrue()
        assertThat(Cache.cachedRecordIds()).doesNotContain(701L)
        assertThat(discards).containsExactly(DiscardReason.UNPARSEABLE_BODY to 1)
    }

    @Test
    fun an_event_stored_while_a_batch_is_sending_goes_out_in_the_same_run() {
        Cache.storeImpression(getTestImpressionEvent())
        var stored = false
        mockService.afterSend = {
            if (!stored) {
                stored = true
                Cache.storeClick(getTestClickEvent())
            }
        }

        assertThat(buildWorker().doWork()).isEqualTo(ListenableWorker.Result.success())
        assertThat(mockService.sent.map { it.keys().asSequence().toSet() })
            .containsExactly(setOf("impressions"), setOf("clicks"))
        assertThat(Cache.cachedRecordIds()).isEmpty()
    }

    @Test
    fun a_stopped_worker_sends_nothing() {
        Cache.storeImpression(getTestImpressionEvent())
        val worker = buildWorker()
        worker.stop(WorkInfo.STOP_REASON_QUOTA)

        assertThat(worker.doWork()).isEqualTo(ListenableWorker.Result.retry())
        assertThat(mockService.sent).isEmpty()
        assertThat(Cache.cachedRecordIds()).hasSize(1)
    }

    @Test
    fun a_stopped_worker_does_not_keep_resending_a_batch_record_by_record() {
        Cache.storeImpression(getTestImpressionEvent())
        Cache.storeClick(getTestClickEvent())
        mockService.script(400)
        val worker = buildWorker()
        mockService.afterSend = { worker.stop(WorkInfo.STOP_REASON_QUOTA) }

        assertThat(worker.doWork()).isEqualTo(ListenableWorker.Result.retry())
        assertThat(mockService.sent).hasSize(1)
        assertThat(Cache.cachedRecordIds()).hasSize(2)
        assertThat(discards).isEmpty()
    }

    @Test
    fun an_exception_retries_and_keeps_the_batch() {
        Cache.storeImpression(getTestImpressionEvent())
        mockService.shouldThrowException = true

        assertThat(buildWorker().doWork()).isEqualTo(ListenableWorker.Result.retry())
        assertThat(Cache.cachedRecordIds()).hasSize(1)
    }

    // ==================== Rejected token ====================

    @Test
    fun a_401_returns_failure_and_keeps_the_batch_without_discard() = assertAuthFailureKeeps(401)

    @Test
    fun a_403_returns_failure_and_keeps_the_batch_without_discard() = assertAuthFailureKeeps(403)

    @Test
    fun after_a_401_the_batch_goes_through_once_the_token_changes() {
        Cache.storePurchase(getTestPurchaseEvent())
        mockService.validToken = "rotated-token"

        assertThat(buildWorker().doWork()).isEqualTo(ListenableWorker.Result.failure())
        assertThat(Cache.cachedRecordIds()).hasSize(1)

        Cache.setup(context, UserIdentity.of("test-user"), "rotated-token")

        assertThat(buildWorker().doWork()).isEqualTo(ListenableWorker.Result.success())
        assertThat(Cache.cachedRecordIds()).isEmpty()
    }

    @Test
    fun while_the_token_is_rejected_only_the_oldest_record_is_sent_as_a_probe() {
        repeat(3) { Cache.storeImpression(getTestImpressionEvent()) }
        mockService.script(401)
        buildWorker().doWork()
        mockService.sent.clear()
        mockService.script(401)

        buildWorker().doWork()

        assertThat(mockService.sent.single().getJSONArray("impressions").length()).isEqualTo(1)
        assertThat(Cache.cachedRecordIds()).hasSize(3)
    }

    @Test
    fun a_probe_that_goes_through_clears_the_mark_and_drains_the_rest() {
        repeat(3) { Cache.storeImpression(getTestImpressionEvent()) }
        mockService.script(401)
        buildWorker().doWork()
        assertThat(Cache.isTokenRejected()).isTrue()
        mockService.sent.clear()

        buildWorker().doWork()

        assertThat(Cache.isTokenRejected()).isFalse()
        assertThat(mockService.sent.map { it.getJSONArray("impressions").length() }).containsExactly(1, 2)
        assertThat(Cache.cachedRecordIds()).isEmpty()
    }

    @Test
    fun a_rejected_token_stops_counting_once_setup_installs_a_different_token() {
        Cache.storeImpression(getTestImpressionEvent())
        mockService.script(401)
        buildWorker().doWork()
        assertThat(Cache.isTokenRejected()).isTrue()

        Cache.setup(context, UserIdentity.of("test-user"), "another-token")

        assertThat(Cache.isTokenRejected()).isFalse()
    }

    // ==================== Helper methods ====================

    private fun sentEventCount(key: String): Int = mockService.sent.sumOf { body ->
        if (body.has(key)) body.getJSONArray(key).length() else 0
    }

    private fun sentImpressionIds(): List<String> = mockService.sent.flatMap { body ->
        val array = body.getJSONArray("impressions")
        (0 until array.length()).map { array.getJSONObject(it).getString("id") }
    }

    private fun assertRetriesAndKeeps(code: Int) {
        Cache.storeImpression(getTestImpressionEvent())
        mockService.script(code)

        assertThat(buildWorker().doWork()).isEqualTo(ListenableWorker.Result.retry())
        assertThat(Cache.cachedRecordIds()).hasSize(1)
        assertThat(discards).isEmpty()
    }

    private fun assertAuthFailureKeeps(code: Int) {
        Cache.storeImpression(getTestImpressionEvent())
        mockService.script(code)

        val result = buildWorker().doWork()

        // failure(), not retry(): retrying resends the same token and only burns attempts.
        assertThat(result).isEqualTo(ListenableWorker.Result.failure())
        assertThat(Cache.cachedRecordIds()).hasSize(1)
        assertThat(discards).isEmpty()
        assertThat(mockService.sent).hasSize(1)
    }

    private fun buildWorker(inputData: Data = Data.EMPTY, attempt: Int = 0): EventEmitterWorker {
        return TestListenableWorkerBuilder<EventEmitterWorker>(context)
            .setInputData(inputData)
            .setRunAttemptCount(attempt)
            .build()
    }

    /** A `/v2/events` 400 body listing the given positions as rejected, one failure per array. */
    private fun failures(vararg rejected: Pair<String, List<Int>>): String {
        val list = rejected.joinToString(",") { (type, indices) ->
            """{"type":"$type","errCode":"bad_request","field":"placement.position","rule":"min","eventIndices":$indices}"""
        }
        return """{"errCode":"bad_request","message":"invalid events","failures":[$list]}"""
    }

    /** Replies 200 unless scripted; records every body it was asked to send. */
    private class MockAnalyticsService : TopsortAnalyticsHttpService.Service {
        val sent = mutableListOf<JSONObject>()
        var shouldThrowException: Boolean = false
        var afterSend: (() -> Unit)? = null

        /** When set, any other token in effect gets a 401, as the real API would answer. */
        var validToken: String? = null

        private val scripted = ArrayDeque<Pair<Int, String?>>()

        fun script(code: Int, body: String? = null) {
            scripted.addLast(code to body)
        }

        override fun reportEvents(body: String): HttpResponse {
            if (shouldThrowException) {
                throw RuntimeException("Mock network exception")
            }
            sent += JSONObject(body)
            afterSend?.invoke()
            val (code, responseBody) = if (validToken != null && Cache.token != validToken) {
                401 to null
            } else {
                scripted.removeFirstOrNull() ?: (200 to null)
            }
            return HttpResponse(code = code, message = if (code in 200..299) "OK" else "Error", body = responseBody)
        }

        override fun reportEvent(event: Event): HttpResponse = error("not used by the worker")
    }
}
