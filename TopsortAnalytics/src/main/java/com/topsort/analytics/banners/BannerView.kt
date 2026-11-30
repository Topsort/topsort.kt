package com.topsort.analytics.banners

import android.content.Context
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.util.Log
import android.view.View
import android.view.ViewTreeObserver
import android.widget.ImageView
import androidx.annotation.VisibleForTesting
import coil.load
import coil.request.ErrorResult
import coil.request.ImageRequest
import com.topsort.analytics.Analytics
import com.topsort.analytics.model.Placement
import com.topsort.analytics.model.auctions.AuctionError
import com.topsort.analytics.model.auctions.EntityType
import kotlinx.coroutines.CancellationException

/** IAB display viewability: the share of the banner's area that must be on screen... */
private const val VIEWABLE_FRACTION = 0.5f

/** ...for this long without interruption. */
private const val VIEWABLE_DURATION_MS = 1000L

/**
 * View for displaying banners powered by auctions.
 *
 * Inflate it from XML as a `com.topsort.analytics.banners.BannerView` element, or create it from
 * code - `BannerView(context)` - which is how it goes inside Jetpack Compose's `AndroidView`.
 *
 * @param context
 * @param attrs AttributeSet from XML inflation, if any. Since this view inherits from `ImageView`
 * you can set attributes as you would with a regular `ImageView`.
 * @param defStyleAttr default style attribute, as for any `View`.
 */
class BannerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : ImageView(context, attrs, defStyleAttr) {

    /**
     * The impression owed to the current winner. Armed only once its creative has loaded, and
     * reported once the banner is viewable: [VIEWABLE_FRACTION] of it visible for
     * [VIEWABLE_DURATION_MS] without interruption, the IAB standard.
     */
    private var pendingImpression: (() -> Unit)? = null

    /** Bumped by every setup(), so a load that finishes for a replaced winner is ignored. */
    private var setupGeneration = 0

    /**
     * The setup() whose creative has already loaded. Coil restarts the request every time the
     * view is attached again, and that reload must not report the render or re-arm the
     * impression a second time.
     */
    private var loadedGeneration = 0

    private val onLayout = ViewTreeObserver.OnGlobalLayoutListener { checkViewability() }
    private val onScroll = ViewTreeObserver.OnScrollChangedListener { checkViewability() }

    // Layout and scroll callbacks stop once nothing moves, so the second has to be timed.
    private val viewableTimer = Runnable { onViewableTimerFired() }
    private var viewableTimerRunning = false

    private val visibleRect = Rect()
    private val drawnRect = RectF()

    /**
     * The banner's area as drawn: its size after its own and every ancestor's scale and rotation,
     * the space [getGlobalVisibleRect] measures in. Positions do not change a size, so offsets
     * and scrolling are left out.
     */
    private fun drawnArea(): Float {
        drawnRect.set(0f, 0f, width.toFloat(), height.toFloat())
        var view: View? = this
        while (view != null) {
            view.matrix.mapRect(drawnRect)
            view = view.parent as? View
        }
        return drawnRect.width() * drawnRect.height()
    }

    /**
     * The fraction of the banner's area on screen, from 0 to 1: zero unless it is shown with
     * every ancestor in a visible window, otherwise the share not clipped away by an ancestor or
     * the window, both measured as drawn, so a scaled banner is judged by what is on screen.
     * Occlusion by a sibling or another window is not detected. Replaceable in tests, where views
     * have no window.
     */
    @VisibleForTesting
    internal var visibleFraction: () -> Float = {
        val shown = isShown && windowVisibility == VISIBLE
        val area = if (shown) drawnArea() else 0f
        if (area <= 0f || !getGlobalVisibleRect(visibleRect)) {
            0f
        } else {
            // At most 1: the visible rect is rounded out to whole pixels.
            (visibleRect.width().toLong() * visibleRect.height() / area).coerceAtMost(1f)
        }
    }

    private fun isViewable() = visibleFraction() >= VIEWABLE_FRACTION

    private fun checkViewability() {
        if (pendingImpression == null) return
        if (!isViewable()) {
            cancelViewableTimer()
        } else if (!viewableTimerRunning) {
            viewableTimerRunning = true
            postDelayed(viewableTimer, VIEWABLE_DURATION_MS)
        }
    }

    private fun onViewableTimerFired() {
        viewableTimerRunning = false
        val report = pendingImpression ?: return
        // Below the threshold now: the next layout or scroll that brings it back starts over.
        if (!isViewable()) return
        pendingImpression = null
        stopWatching()
        report()
    }

    private fun cancelViewableTimer() {
        removeCallbacks(viewableTimer)
        viewableTimerRunning = false
    }

    private fun cancelPendingImpression() {
        pendingImpression = null
        cancelViewableTimer()
        stopWatching()
    }

    private fun startWatching() {
        // Idempotent: attaching merges a floating observer's listeners into the window's before
        // onAttachedToWindow runs, and remove() only takes the first copy.
        stopWatching()
        viewTreeObserver.addOnGlobalLayoutListener(onLayout)
        viewTreeObserver.addOnScrollChangedListener(onScroll)
    }

    private fun stopWatching() {
        viewTreeObserver.removeOnGlobalLayoutListener(onLayout)
        viewTreeObserver.removeOnScrollChangedListener(onScroll)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // Detached and re-attached without a new setup - an off-screen pager page - still owes it.
        if (pendingImpression != null) startWatching()
    }

    override fun onDetachedFromWindow() {
        // The second on screen restarts from zero; the impression itself is still owed.
        cancelViewableTimer()
        stopWatching()
        super.onDetachedFromWindow()
    }

    // Hiding or showing the banner need not bring a layout or a scroll (an INVISIBLE ancestor, the
    // app going to the background and back), so neither callback would notice. The second starts
    // over. Protected hooks rather than the public onVisibilityAggregated, which would widen the API.
    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        checkViewability()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        checkViewability()
    }

    private var onNoWinnersCallback: (() -> Unit)? = null
    private var onErrorCallback: ((Throwable) -> Unit)? = null
    private var onImageLoadCallback: (() -> Unit)? = null
    private var onAuctionErrorCallback: ((AuctionError) -> Unit)? = null

    /**
     * Set a callback to be invoked when no winners are returned from the auction.
     *
     * @param callback function to invoke when no winners are returned
     * @return this BannerView instance for method chaining
     */
    fun onNoWinners(callback: () -> Unit): BannerView {
        this.onNoWinnersCallback = callback
        return this
    }

    /**
     * Set a callback to be invoked when an error occurs during the auction or image loading.
     *
     * @param callback function to invoke when an error occurs
     * @return this BannerView instance for method chaining
     */
    fun onError(callback: (Throwable) -> Unit): BannerView {
        this.onErrorCallback = callback
        return this
    }

    /**
     * Set a callback to be invoked when a specific auction error occurs.
     *
     * @param callback function to invoke when an auction error occurs
     * @return this BannerView instance for method chaining
     */
    fun onAuctionError(callback: (AuctionError) -> Unit): BannerView {
        this.onAuctionErrorCallback = callback
        return this
    }

    /**
     * Set a callback to be invoked when the banner image is successfully loaded.
     *
     * @param callback function to invoke when the image is loaded
     * @return this BannerView instance for method chaining
     */
    fun onImageLoad(callback: () -> Unit): BannerView {
        this.onImageLoadCallback = callback
        return this
    }

    /**
     * Setup the banner in the view by running an auction in the background.
     *
     * @param config a BannerConfig object that specifies the parameters for the auction
     * @param path identifier for the activity where the banner is displayed. It's recommended to be the deeplink for the view.
     * @param location ignored: the events API has no location on a placement, so it is not sent.
     * To tell banners on the same screen apart, put the slot in [path] instead.
     * @param onClick callback for when the banner is clicked. Usually this should navigate to an activity related to the banner (e.g. the product page for the product shown in the banner).
     * @receiver
     */
    suspend fun setup(
        config: BannerConfig,
        path: String,
        location: String?,
        onClick: (String, EntityType) -> Unit
    ) {
        try {
            val result = runBannerAuction(config)
            if (result != null) {
                setup(result, path, location, onClick)
            } else {
                onNoWinnersCallback?.invoke()
            }
        } catch (e: AuctionError.EmptyResponse) {
            onNoWinnersCallback?.invoke()
        } catch (e: AuctionError.HttpError) {
            Log.e("BannerView", "HttpError: ${e.message}")
            onAuctionErrorCallback?.invoke(e)
            onErrorCallback?.invoke(e)
        } catch (e: AuctionError.InvalidNumberAuctions) {
            onAuctionErrorCallback?.invoke(e)
            onErrorCallback?.invoke(e)
        } catch (e: AuctionError.SerializationError) {
            onAuctionErrorCallback?.invoke(e)
            onErrorCallback?.invoke(e)
        } catch (e: AuctionError.DeserializationError) {
            onAuctionErrorCallback?.invoke(e)
            onErrorCallback?.invoke(e)
        } catch (e: CancellationException) {
            // The caller's scope was cancelled - navigating away, usually. Reporting it through
            // onError would hand the host a spurious failure and keep running past the scope.
            throw e
        } catch (e: Throwable) {
            onErrorCallback?.invoke(e)
        }
    }

    /**
     * Display a banner you have already won, and report its render, impression and clicks.
     *
     * Use this when the auction is yours to run - your own HTTP stack, your own auth, retries or
     * telemetry, or a winner you resolved earlier and cached. Map whatever your auction returned
     * onto [BannerResponse] and this view does the rest: loads the creative; reports the render
     * once it has loaded, since only then is the ad in the view; reports the impression once the
     * banner is viewable by the IAB standard - at least half of it on screen for one continuous
     * second, not merely laid out, which happens below the fold too - and reports a click when it
     * is tapped. A creative that fails to load reports neither a render nor an impression. Call
     * from the main thread.
     *
     * The point of this overload is that reporting stays here. The impression must fire once per
     * resolved bid, when the ad is really on screen - not on every redraw, recomposition or view
     * rebind - and getting that wrong is billable on a CPM campaign. Owning your auction should
     * not mean owning that too.
     *
     * No [AuctionError] is thrown or reported here, because no auction is run: you handled that
     * before calling. [onNoWinners] is likewise never invoked - an absent winner means there is
     * nothing to show, so do not call this at all.
     *
     * @param winner the winning bid to display, from [runBannerAuction] or from your own auction.
     * @param path identifier for the screen where the banner is displayed. Prefer the real route
     * or deeplink - a constant here makes every per-page report collapse into one bucket.
     * @param location ignored: the events API has no location on a placement, so it is not sent.
     * To tell banners on the same screen apart, put the slot in [path] instead.
     * @param onClick callback for when the banner is clicked, receiving the winner's entity id and
     * type. Usually this navigates to whatever the banner advertises.
     */
    fun setup(
        winner: BannerResponse,
        path: String,
        location: String?,
        onClick: (String, EntityType) -> Unit
    ) {
        val placement = Placement(path = path, location = location)

        // A second setup replaces the pending impression: that banner never became viewable.
        cancelPendingImpression()
        val generation = ++setupGeneration

        this.load(winner.url) {
            listener(
                onSuccess = { _, _ ->
                    if (generation == setupGeneration && generation != loadedGeneration) {
                        loadedGeneration = generation
                        Analytics.reportRender(
                            resolvedBidId = winner.resolvedBidId,
                            placement = placement
                        )
                        onImageLoadCallback?.invoke()
                        pendingImpression = {
                            Analytics.reportImpressionPromoted(
                                resolvedBidId = winner.resolvedBidId,
                                placement = placement
                            )
                        }
                        startWatching()
                        checkViewability()
                    }
                },
                // Nothing to cancel: the impression is armed only once a load succeeds, and a
                // reload that fails after a re-attach does not undo the one already owed.
                onError = { _: ImageRequest, error: ErrorResult ->
                    onErrorCallback?.invoke(error.throwable)
                }
            )
        }
        this.setOnClickListener {
            Analytics.reportClickPromoted(
                resolvedBidId = winner.resolvedBidId,
                placement = placement
            )
            onClick(winner.id, winner.type)
        }
    }
}