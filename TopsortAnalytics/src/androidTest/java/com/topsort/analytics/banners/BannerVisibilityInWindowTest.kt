package com.topsort.analytics.banners

import android.os.SystemClock
import android.view.Choreographer
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import coil.Coil
import com.topsort.analytics.Analytics
import com.topsort.analytics.EventPipelineHarness
import com.topsort.analytics.FakeAnalyticsHttpService
import com.topsort.analytics.ReportedBids
import com.topsort.analytics.UserIdentity
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.within
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The viewability gate against a real window: attach, detach, layout and scroll are the
 * framework's own, the visible fraction is the real one, and the second runs on the real clock.
 * BannerViewViewabilityTest covers the same logic with the fraction stubbed and the clock driven
 * exactly; this covers the fraction and the lifecycle wiring.
 */
@RunWith(AndroidJUnit4::class)
class BannerVisibilityInWindowTest {

    private companion object {
        const val BANNER_HEIGHT_PX = 200
    }

    private lateinit var scenario: ActivityScenario<BannerHostActivity>
    private lateinit var fake: FakeAnalyticsHttpService
    private lateinit var bannerView: BannerView

    @Before
    fun setUp() {
        fake = EventPipelineHarness.install()
        Analytics.setup(EventPipelineHarness.application, UserIdentity.of("test-user-id"), EventPipelineHarness.TOKEN)
        loadEveryCreative(EventPipelineHarness.application)
        scenario = ActivityScenario.launch(BannerHostActivity::class.java)
        scenario.onActivity { activity ->
            check(activity.scrollView.height < BannerHostActivity.SPACER_HEIGHT_PX) {
                "viewport taller than the spacer; the banner would not start below the fold"
            }
            bannerView = BannerView(activity, attributeSet(activity))
            activity.column.addView(bannerView, MATCH_PARENT, BANNER_HEIGHT_PX)
        }
        settle()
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

    /**
     * Lets the framework run the traversal a scroll or layout change scheduled. Traversals run on
     * a vsync frame, after the main looper is already idle, so idle alone is not enough. Two
     * frames, not one: a frame callback runs *before* that frame's traversal, so the first only
     * proves a frame happened and the second proves the traversal did.
     */
    private fun settle() {
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        repeat(2) {
            val frame = CountDownLatch(1)
            scenario.onActivity { Choreographer.getInstance().postFrameCallback { frame.countDown() } }
            check(frame.await(10, TimeUnit.SECONDS)) { "no frame within 10s" }
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }

    private fun reportedBids() = fake.reportedImpressionBids()

    /** Instant, not smooth: a smooth scroll animates after waitForIdleSync returns. */
    private fun scrollToBanner() {
        scenario.onActivity { it.scrollView.scrollTo(0, BannerHostActivity.SPACER_HEIGHT_PX) }
        settle()
    }

    /** Past the one continuous second the impression waits for, then lets the main thread catch up. */
    private fun waitPastViewableSecond() {
        SystemClock.sleep(1_100)
        settle()
    }

    private fun fraction(): Float {
        var result = 0f
        scenario.onActivity { result = bannerView.visibleFraction() }
        return result
    }

    @Test
    fun a_banner_below_the_fold_reports_nothing() {
        scenario.onActivity { bannerView.setup(bannerWinner("bid-below-fold"), "/home", null) { _, _ -> } }
        waitPastViewableSecond()

        assertThat(fraction()).isZero()
        assertThat(reportedBids()).isEmpty()
    }

    @Test
    fun scrolling_the_banner_into_view_reports_the_impression_once() {
        scenario.onActivity { bannerView.setup(bannerWinner("bid-scrolled"), "/home", null) { _, _ -> } }
        settle()

        scrollToBanner()
        waitPastViewableSecond()

        assertThat(fraction()).isEqualTo(1f)
        assertThat(reportedBids()).containsExactly("bid-scrolled")
    }

    /**
     * The real-world ordering for pooled and paged views: setup() before the view has a window.
     * Attaching merges the floating observer's listeners into the window's; the report must still
     * happen exactly once.
     */
    @Test
    fun setup_before_attach_reports_once_when_scrolled_into_view() {
        lateinit var late: BannerView
        scenario.onActivity { activity ->
            late = BannerView(activity, attributeSet(activity))
            late.setup(bannerWinner("bid-setup-before-attach"), "/home", null) { _, _ -> }
            activity.column.addView(late, MATCH_PARENT, BANNER_HEIGHT_PX)
        }
        settle()
        assertThat(reportedBids()).isEmpty()

        scenario.onActivity { it.scrollView.scrollTo(0, BannerHostActivity.SPACER_HEIGHT_PX + BANNER_HEIGHT_PX) }
        waitPastViewableSecond()
        ReportedBids.clear()
        scenario.onActivity { it.scrollView.scrollBy(0, -10) }
        waitPastViewableSecond()

        assertThat(reportedBids()).containsExactly("bid-setup-before-attach")
    }

    @Test
    fun a_banner_detached_and_reattached_without_a_new_setup_still_reports_once() {
        scenario.onActivity { bannerView.setup(bannerWinner("bid-reattached"), "/home", null) { _, _ -> } }
        settle()
        scenario.onActivity { it.column.removeView(bannerView) }
        settle()
        scenario.onActivity { it.column.addView(bannerView, MATCH_PARENT, BANNER_HEIGHT_PX) }
        settle()

        scrollToBanner()
        waitPastViewableSecond()

        assertThat(reportedBids()).containsExactly("bid-reattached")
    }

    /** A banner created from code, as inside Compose's AndroidView, works like an inflated one. */
    @Test
    fun a_banner_created_from_code_reports_once_on_screen() {
        lateinit var fromCode: BannerView
        scenario.onActivity { activity ->
            fromCode = BannerView(activity)
            activity.column.addView(fromCode, MATCH_PARENT, BANNER_HEIGHT_PX)
            fromCode.setup(bannerWinner("bid-from-code"), "/home", null) { _, _ -> }
        }
        settle()
        scenario.onActivity { it.scrollView.scrollTo(0, BannerHostActivity.SPACER_HEIGHT_PX + BANNER_HEIGHT_PX) }
        waitPastViewableSecond()

        assertThat(reportedBids()).containsExactly("bid-from-code")
    }

    /**
     * A banner already on screen when setup() runs is owed its impression a second later, with
     * nothing moving: no layout or scroll callback arrives to notice the second has passed.
     */
    @Test
    fun a_banner_already_on_screen_reports_a_second_later_without_moving() {
        scrollToBanner()
        scenario.onActivity { bannerView.setup(bannerWinner("bid-already-visible"), "/home", null) { _, _ -> } }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        assertThat(reportedBids()).isEmpty()

        SystemClock.sleep(1_100)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()

        assertThat(reportedBids()).containsExactly("bid-already-visible")
    }

    /**
     * A banner drawn smaller than its layout, as a carousel page transformer scales its pages, is
     * judged by what is drawn: fully on screen at 0.6 scale is all of it, not the 36% its layout
     * size would make it.
     */
    @Test
    fun a_scaled_banner_fully_on_screen_counts_as_fully_visible() {
        scenario.onActivity {
            bannerView.scaleX = 0.6f
            bannerView.scaleY = 0.6f
            bannerView.setup(bannerWinner("bid-scaled"), "/home", null) { _, _ -> }
        }
        scrollToBanner()
        waitPastViewableSecond()

        assertThat(fraction()).isCloseTo(1f, within(0.02f))
        assertThat(reportedBids()).containsExactly("bid-scaled")
    }

    /** Half the banner's area is the line: 40% on screen for a second is not viewable, 60% is. */
    @Test
    fun the_real_fraction_counts_only_a_banner_at_least_half_on_screen() {
        scenario.onActivity { bannerView.setup(bannerWinner("bid-half"), "/home", null) { _, _ -> } }
        settle()
        val visibleAt = { px: Int ->
            scenario.onActivity {
                it.scrollView.scrollTo(0, BannerHostActivity.SPACER_HEIGHT_PX + px - it.scrollView.height)
            }
            waitPastViewableSecond()
        }

        visibleAt(BANNER_HEIGHT_PX * 2 / 5)
        assertThat(fraction()).isCloseTo(0.4f, within(0.01f))
        assertThat(reportedBids()).isEmpty()

        visibleAt(BANNER_HEIGHT_PX * 3 / 5)
        assertThat(fraction()).isCloseTo(0.6f, within(0.01f))
        assertThat(reportedBids()).containsExactly("bid-half")
    }
}
