package com.topsort.analytics.banners

import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import coil.Coil
import com.topsort.analytics.Analytics
import com.topsort.analytics.EventPipelineHarness
import com.topsort.analytics.FakeAnalyticsHttpService
import com.topsort.analytics.UserIdentity
import com.topsort.analytics.model.ClickEvent
import com.topsort.analytics.model.RenderEvent
import com.topsort.analytics.model.auctions.EntityType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The overload that takes a winner someone else resolved.
 *
 * It exists so that running your own auction - your HTTP stack, your auth, a winner you cached -
 * does not also mean owning when the impression fires. That trigger is the part that costs money
 * when it goes wrong, so it stays in the SDK even when the auction does not.
 */
@RunWith(AndroidJUnit4::class)
class BannerWinnerSetupTest {

    private companion object {
        const val BANNER_HEIGHT_PX = 200
    }

    private lateinit var scenario: ActivityScenario<BannerHostActivity>
    private lateinit var bannerView: BannerView
    private lateinit var fake: FakeAnalyticsHttpService

    private val winner = BannerResponse(
        id = "p_SA0238",
        type = EntityType.PRODUCT,
        url = "https://example.invalid/creative.png",
        resolvedBidId = "resolved-bid-from-our-own-auction",
    )

    @Before
    fun setUp() {
        fake = EventPipelineHarness.install()
        Analytics.setup(
            EventPipelineHarness.application,
            UserIdentity.of("test-user-id"),
            EventPipelineHarness.TOKEN,
        )
        loadEveryCreative(EventPipelineHarness.application)
        // Coil loads a creative only into a view attached to a window, so the banner gets a real
        // one. The impression's timing is covered by BannerVisibilityInWindowTest.
        scenario = ActivityScenario.launch(BannerHostActivity::class.java)
        scenario.onActivity { activity ->
            bannerView = BannerView(activity, attributeSet(activity))
            activity.column.addView(bannerView, MATCH_PARENT, BANNER_HEIGHT_PX)
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }

    @After
    fun tearDown() {
        try {
            if (::scenario.isInitialized) scenario.close()
        } finally {
            Coil.reset()
            EventPipelineHarness.uninstall()
        }
    }

    /** A click reports against the supplied bid and hands the entity back to the caller. */
    @Test
    fun a_click_reports_the_supplied_bid_and_invokes_onClick() {
        runBlocking(Dispatchers.Main) {
        var clickedId: String? = null
        var clickedType: EntityType? = null

        bannerView.setup(winner, path = "/search", location = "banner_top") { id, type ->
            clickedId = id
            clickedType = type
        }
        bannerView.performClick()
        EventPipelineHarness.runPendingEventWork()

        assertThat(clickedId).isEqualTo(winner.id)
        assertThat(clickedType).isEqualTo(winner.type)
        assertThat(fake.sent.filterIsInstance<ClickEvent>().flatMap { it.clicks }
            .map { it.resolvedBidId })
            .containsExactly(winner.resolvedBidId)
        }
    }

    /**
     * The render fires once the creative has loaded - the ad is then in the view - not gated on
     * visibility the way the impression is.
     */
    @Test
    fun a_loaded_creative_reports_a_render_for_the_supplied_bid() {
        setupAndAwaitLoad(setups = 1)
        EventPipelineHarness.runPendingEventWork()

        assertThat(fake.sent.filterIsInstance<RenderEvent>().flatMap { it.renders }
            .map { it.resolvedBidId })
            .containsExactly(winner.resolvedBidId)
    }

    /**
     * A caller wrapping this view in Compose's `AndroidView` re-invokes `update` - and so
     * `setup()` - on every recomposition, with the same winner, because no new auction ran. That
     * must not re-report the render, the same "one bid, one report" rule [ReportedRenderBids]
     * enforces.
     */
    @Test
    fun a_repeated_setup_with_the_same_winner_reports_the_render_once() {
        // A setup replaced before its creative loads never reports, so only the last one does.
        setupAndAwaitLoad(setups = 3)
        EventPipelineHarness.runPendingEventWork()

        assertThat(fake.sent.filterIsInstance<RenderEvent>().flatMap { it.renders }
            .map { it.resolvedBidId })
            .containsExactly(winner.resolvedBidId)
    }

    /**
     * Calls setup() [setups] times back to back on the main thread, then waits for the creative
     * to load. The load completes on the main looper, so it cannot run inside the same block.
     */
    private fun setupAndAwaitLoad(setups: Int) {
        val loaded = CountDownLatch(1)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            bannerView.onImageLoad { loaded.countDown() }
            repeat(setups) {
                bannerView.setup(winner, path = "/search", location = "banner_top") { _, _ -> }
            }
        }
        assertThat(loaded.await(30, TimeUnit.SECONDS)).describedAs("creative loaded").isTrue()
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }

    /**
     * The path the caller passed is the path reported. The location is not: the events API has
     * no location on a placement, so the SDK no longer sends it.
     */
    @Test
    fun the_reported_click_carries_the_path_but_not_the_location() {
        runBlocking(Dispatchers.Main) {
        bannerView.setup(winner, path = "/search", location = "banner_top") { _, _ -> }
        bannerView.performClick()
        EventPipelineHarness.runPendingEventWork()

        val click = fake.sent.filterIsInstance<ClickEvent>().flatMap { it.clicks }.single()
        assertThat(click.placement.path).isEqualTo("/search")
        assertThat(click.placement.location).isNull()
        }
    }

    /**
     * The creative fails to load, so it never reaches the view and there is no render to report.
     */
    @Test
    fun a_creative_that_fails_to_load_reports_no_render() {
        failEveryCreative(EventPipelineHarness.application)
        val failed = CountDownLatch(1)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            bannerView.onError { failed.countDown() }
                .setup(winner, path = "/search", location = null) { _, _ -> }
        }

        assertThat(failed.await(30, TimeUnit.SECONDS)).describedAs("creative load failed").isTrue()
        instrumentation.waitForIdleSync()
        EventPipelineHarness.runPendingEventWork()
        assertThat(fake.rendersSent).isEmpty()
    }

    /**
     * No auction is run, so onNoWinners has nothing to describe - an absent winner means the
     * caller should not have called this at all.
     */
    @Test
    fun it_never_reports_no_winners() {
        runBlocking(Dispatchers.Main) {
        var sawNoWinners = false

        bannerView
            .onNoWinners { sawNoWinners = true }
            .setup(winner, path = "/search", location = null) { _, _ -> }

        assertThat(sawNoWinners).isFalse()
        }
    }
}
