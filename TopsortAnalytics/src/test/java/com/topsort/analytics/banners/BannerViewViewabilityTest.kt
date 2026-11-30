package com.topsort.analytics.banners

import android.app.Activity
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.os.SystemClock
import android.widget.FrameLayout
import coil.Coil
import coil.ImageLoader
import coil.decode.DataSource
import coil.intercept.Interceptor
import coil.request.ErrorResult
import coil.request.ImageResult
import coil.request.SuccessResult
import com.topsort.analytics.Analytics
import com.topsort.analytics.model.auctions.EntityType
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.io.IOException
import java.time.Duration

/**
 * When a banner's render and impression are reported.
 *
 * A render means the creative is in the app, so it waits for the image to load. An impression is
 * the IAB viewable standard: at least half the banner on screen for one continuous second. The
 * visible fraction is stubbed here, the real one needs a real window and is covered by
 * BannerVisibilityInWindowTest; these tests pin the clock, which a device cannot do exactly.
 */
@RunWith(RobolectricTestRunner::class)
class BannerViewViewabilityTest {

    private companion object {
        const val SIZE_PX = 100
    }

    private lateinit var activity: Activity
    private lateinit var parent: FrameLayout
    private lateinit var bannerView: BannerView
    private var fraction = 0f

    /** When the last creative loaded, which is when its impression was armed. */
    private var armedAt = -1L

    @Before
    fun setUp() {
        mockkObject(Analytics)
        every { Analytics.reportRender(any(), any(), any(), any(), any(), any(), any(), any()) } just runs
        every {
            Analytics.reportImpressionPromoted(any(), any(), any(), any(), any(), any(), any(), any())
        } just runs
        creativeLoads(true)

        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        parent = FrameLayout(activity)
        activity.setContentView(parent)
        bannerView = BannerView(activity)
        bannerView.visibleFraction = { fraction }
        bannerView.onImageLoad { armedAt = SystemClock.uptimeMillis() }
        parent.addView(bannerView, SIZE_PX, SIZE_PX)
        idle()
        // Coil waits for a measured view before loading; an unmeasured one would never load.
        check(bannerView.width == SIZE_PX) { "banner not laid out" }
    }

    @After
    fun tearDown() {
        unmockkAll()
        Coil.reset()
    }

    /** Every request completes from memory, succeeding or failing, without touching the network. */
    private fun creativeLoads(succeeds: Boolean) {
        val interceptor = object : Interceptor {
            override suspend fun intercept(chain: Interceptor.Chain): ImageResult =
                if (succeeds) {
                    SuccessResult(ColorDrawable(0), chain.request, DataSource.MEMORY)
                } else {
                    ErrorResult(null, chain.request, IOException("creative failed to load"))
                }
        }
        Coil.setImageLoader(
            ImageLoader.Builder(RuntimeEnvironment.getApplication())
                .components { add(interceptor) }
                .build()
        )
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun advance(millis: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))

    /**
     * Runs the clock to [millis] after [since]. Robolectric moves the clock while setup() runs
     * Coil, so a relative advance after it returns would be a few milliseconds late.
     */
    private fun advanceTo(since: Long, millis: Long) = advance(since + millis - SystemClock.uptimeMillis())

    private fun layoutPass() = bannerView.viewTreeObserver.dispatchOnGlobalLayout()

    private fun winner(resolvedBidId: String) = BannerResponse(
        id = "p_SA0238",
        type = EntityType.PRODUCT,
        url = "https://example.invalid/creative.png",
        resolvedBidId = resolvedBidId,
    )

    private fun setup(resolvedBidId: String) {
        bannerView.setup(winner(resolvedBidId), path = "/home", location = null) { _, _ -> }
        idle()
    }

    private fun verifyRenders(resolvedBidId: String, times: Int) = verify(exactly = times) {
        Analytics.reportRender(resolvedBidId, any(), any(), any(), any(), any(), any(), any())
    }

    private fun verifyImpressions(resolvedBidId: String, times: Int) = verify(exactly = times) {
        Analytics.reportImpressionPromoted(resolvedBidId, any(), any(), any(), any(), any(), any(), any())
    }

    @Test
    fun a_creative_that_fails_to_load_reports_neither_a_render_nor_an_impression() {
        creativeLoads(false)
        var error: Throwable? = null
        bannerView.onError { error = it }
        fraction = 1f

        setup("bid-failed-load")
        layoutPass()
        advance(5_000)

        verifyRenders("bid-failed-load", 0)
        verifyImpressions("bid-failed-load", 0)
        assertThat(error).isInstanceOf(IOException::class.java)
    }

    /** Not gated on visibility: a loaded creative below the fold is still rendered. */
    @Test
    fun a_creative_that_loads_reports_the_render_once() {
        fraction = 0f

        setup("bid-loaded")
        layoutPass()
        advance(5_000)

        verifyRenders("bid-loaded", 1)
        verifyImpressions("bid-loaded", 0)
    }

    @Test
    fun half_visible_for_999_ms_is_no_impression_and_1000_ms_is_exactly_one() {
        fraction = 0.5f

        setup("bid-viewable")
        advanceTo(armedAt, 999)
        verifyImpressions("bid-viewable", 0)

        advanceTo(armedAt, 1_000)
        verifyImpressions("bid-viewable", 1)

        layoutPass()
        advance(5_000)
        verifyImpressions("bid-viewable", 1)
    }

    @Test
    fun dropping_below_half_resets_the_second() {
        fraction = 1f
        setup("bid-interrupted")
        advance(500)

        fraction = 0.49f
        layoutPass()
        fraction = 1f
        val restartedAt = SystemClock.uptimeMillis()
        layoutPass()

        advanceTo(restartedAt, 999)
        verifyImpressions("bid-interrupted", 0)
        advanceTo(restartedAt, 1_000)
        verifyImpressions("bid-interrupted", 1)
    }

    /** No callback saw it leave, but the timer checks again before it reports. */
    @Test
    fun a_banner_below_half_when_the_second_ends_reports_nothing_until_it_is_back() {
        fraction = 1f
        setup("bid-gone-quietly")
        advance(500)
        fraction = 0f
        advance(5_000)
        verifyImpressions("bid-gone-quietly", 0)

        fraction = 1f
        layoutPass()
        advance(1_000)
        verifyImpressions("bid-gone-quietly", 1)
    }

    @Test
    fun a_second_setup_cancels_the_first_impression() {
        fraction = 1f
        setup("bid-replaced")
        advance(500)

        setup("bid-replacement")
        advanceTo(armedAt, 999)
        verifyImpressions("bid-replaced", 0)
        verifyImpressions("bid-replacement", 0)

        advanceTo(armedAt, 1_000)
        verifyImpressions("bid-replaced", 0)
        verifyImpressions("bid-replacement", 1)
    }

    /** Detaching restarts the second; the impression is still owed if the banner comes back. */
    @Test
    fun detaching_before_the_second_ends_reports_nothing() {
        fraction = 1f
        setup("bid-detached")
        advance(500)

        parent.removeView(bannerView)
        advance(5_000)
        verifyImpressions("bid-detached", 0)

        parent.addView(bannerView, SIZE_PX, SIZE_PX)
        idle()
        layoutPass()
        advance(1_000)
        verifyImpressions("bid-detached", 1)
    }

    /**
     * Coil restarts the image request every time the view is attached again, so the creative
     * loads a second time for the same setup(). That reload is not a new render, and the
     * impression it would re-arm was already reported.
     */
    @Test
    fun a_reattached_banner_reports_its_render_and_impression_once() {
        fraction = 1f
        setup("bid-reattached")
        advanceTo(armedAt, 1_000)
        verifyImpressions("bid-reattached", 1)

        parent.removeView(bannerView)
        idle()
        parent.addView(bannerView, SIZE_PX, SIZE_PX)
        idle()
        layoutPass()
        advance(5_000)

        verifyRenders("bid-reattached", 1)
        verifyImpressions("bid-reattached", 1)
    }

    /**
     * Hiding the banner (an INVISIBLE ancestor, the app going to the background) need not bring a
     * layout or a scroll, yet it left the screen. The second starts over when it is shown again.
     *
     * The framework reports the change through onVisibilityAggregated, but only from a visible
     * window, and Robolectric's never is. So the call is made here as the framework would make it.
     */
    @Test
    fun hiding_and_showing_the_banner_restarts_the_second() {
        fraction = 1f
        setup("bid-hidden")
        advance(500)

        fraction = 0f
        bannerView.onVisibilityAggregated(false)
        fraction = 1f
        val shownAt = SystemClock.uptimeMillis()
        bannerView.onVisibilityAggregated(true)

        advanceTo(shownAt, 999)
        verifyImpressions("bid-hidden", 0)
        advanceTo(shownAt, 1_000)
        verifyImpressions("bid-hidden", 1)
    }
}
