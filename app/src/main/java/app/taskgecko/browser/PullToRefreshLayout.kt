package app.taskgecko.browser

import android.content.Context
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.ProgressBar
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.PanZoomController
import kotlin.math.abs

private const val REFRESH_PULL_DP = 240f

/**
 * Pull-to-refresh wrapper for GeckoView. GeckoView's PanZoomController owns the gesture stream,
 * so on ACTION_DOWN we ask it for the input detail (without touching the child a second time) and
 * only start a pull when the page is unhandled at its top edge. All other events go straight to
 * GeckoView, so scrolling, zooming and links work normally. A 48dp spinner at the top shows the
 * refresh; a release past the threshold reloads the current session and keeps the spinner until
 * Gecko reports that the new page finished loading.
 */
class PullToRefreshLayout(context: Context) : FrameLayout(context) {
    /**
     * The Firefox view. The refresh spinner is added in the constructor, so GeckoView is not
     * necessarily child 0; look it up by type instead of assuming an index.
     */
    private val webView: GeckoView?
        get() {
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child is GeckoView) return child
            }
            return null
        }
    private val threshold = REFRESH_PULL_DP * context.resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val spinnerSize = (48f * context.resources.displayMetrics.density).toInt()
    private val spinnerTop = (12f * context.resources.displayMetrics.density).toInt()

    private val spinner = ProgressBar(context).apply {
        isIndeterminate = true
        visibility = View.GONE
        val attrs = context.obtainStyledAttributes(intArrayOf(android.R.attr.colorAccent))
        val accent = attrs.getColor(0, 0xFF8A61FF.toInt())
        attrs.recycle()
        indeterminateTintList = ColorStateList.valueOf(accent)
    }

    /** Called when the user pulls past the threshold and releases. */
    var onRefresh: (() -> Unit)? = null

    private var pullEnabled = true
    private var overscrollDisabled = false
    private var pageScrollY = 0
    private var pullGate: () -> Boolean = { true }
    private var downX = 0f
    private var downY = 0f
    @Volatile
    private var pullAllowed = false
    /** Invalidates Gecko's asynchronous input-detail answers from an older gesture. */
    private var gesture = 0
    private var pulling = false
    private var distance = 0f
    private var refreshing = false
    private val refreshTimeout = Runnable { setRefreshing(false) }

    init {
        addView(
            spinner,
            LayoutParams(spinnerSize, spinnerSize).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                topMargin = spinnerTop
            },
        )
    }

    override fun onViewAdded(child: View) {
        super.onViewAdded(child)
        // GeckoView is added after this layout is constructed; keep the spinner above the page.
        if (child !== spinner && spinner.parent === this) bringChildToFront(spinner)
    }

    /** Gates only the pull gesture; normal touches always reach GeckoView. */
    fun setPullEnabled(enabled: Boolean) {
        pullEnabled = enabled
        if (!enabled) resetPull()
    }

    /** Extra conditions from the controller (reader mode, fullscreen, load cooldown, ...). */
    fun setPullGate(gate: () -> Boolean) {
        pullGate = gate
    }

    /** Updated in real time by GeckoSession.CompositorScrollDelegate. */
    fun onPageScrolled(y: Int) {
        pageScrollY = y
    }

    /** Pages with CSS overscroll-behavior-y: none/contain opt out of pull-to-refresh. */
    fun setOverscrollDisabled(disabled: Boolean) {
        overscrollDisabled = disabled
    }

    fun setRefreshing(active: Boolean) {
        removeCallbacks(refreshTimeout)
        refreshing = active
        if (!active) {
            resetPull()
            return
        }
        gesture++
        pulling = false
        distance = threshold
        spinner.translationY = 0f
        spinner.alpha = 1f
        spinner.visibility = View.VISIBLE
        // A page that hangs without ever reporting onPageStop must not spin forever.
        postDelayed(refreshTimeout, 15_000L)
    }

    private fun resetPull() {
        gesture++
        pullAllowed = false
        pulling = false
        distance = 0f
        spinner.visibility = View.GONE
        spinner.translationY = 0f
        spinner.alpha = 1f
    }

    private fun canStartPull(dy: Float, dx: Float): Boolean =
        pullEnabled && !refreshing && !overscrollDisabled && pullAllowed &&
            pageScrollY <= 0 && dy > touchSlop && abs(dy) > abs(dx) && pullGate()

    /**
     * Gecko reports whether the touched scroll chain can overscroll towards the top. The flag
     * SCROLLABLE_FLAG_TOP means there is content above this point, so it must be clear; a vertical
     * overscroll direction means the root scroller can be pulled. A completely non-scrollable
     * document (UNHANDLED, no scrollable directions) can also be pulled.
     */
    private fun allowsPull(detail: PanZoomController.InputResultDetail?): Boolean {
        if (detail == null) return false
        val handled = detail.handledResult()
        if (handled == PanZoomController.INPUT_RESULT_HANDLED_CONTENT ||
            handled == PanZoomController.INPUT_RESULT_IGNORED
        ) {
            return false
        }
        val scroll = detail.scrollableDirections()
        val overscroll = detail.overscrollDirections()
        if (scroll and PanZoomController.SCROLLABLE_FLAG_TOP != 0) return false
        if (overscroll and PanZoomController.OVERSCROLL_FLAG_VERTICAL != 0) return true
        return handled == PanZoomController.INPUT_RESULT_UNHANDLED &&
            overscroll and PanZoomController.OVERSCROLL_FLAG_HORIZONTAL == 0
    }

    /**
     * Dispatches one event to Gecko's PanZoomController and records whether a pull is allowed.
     * Gecko's input detail can resolve asynchronously, so answers from an older gesture are ignored.
     */
    private fun dispatchForDetail(event: MotionEvent, token: Int) {
        val view = webView ?: return
        view.onTouchEventForDetailResult(event).accept(
            { detail -> if (token == gesture) pullAllowed = allowsPull(detail) },
            { if (token == gesture) pullAllowed = false },
        )
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        // Claim the gesture from ACTION_DOWN; onTouchEvent then receives DOWN once and forwards
        // every event to GeckoView itself (calling handleDown here too would send DOWN twice).
        return event.actionMasked == MotionEvent.ACTION_DOWN
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val view = webView
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                resetPull()
                dispatchForDetail(event, gesture)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = event.y - downY
                val dx = event.x - downX
                if (!pulling) {
                    if (!canStartPull(dy, dx)) dispatchForDetail(event, gesture)
                    if (canStartPull(dy, dx)) {
                        pulling = true
                        // Tell Gecko's gesture detector that the parent took over this stream.
                        val cancel = MotionEvent.obtain(
                            event.downTime,
                            event.eventTime,
                            MotionEvent.ACTION_CANCEL,
                            downX,
                            downY,
                            0,
                        )
                        view?.onTouchEvent(cancel)
                        cancel.recycle()
                    }
                }
                if (pulling) {
                    distance = (threshold * 1.35f).coerceAtMost((dy - touchSlop) * 0.55f)
                        .coerceAtLeast(0f)
                    spinner.translationY = (distance * 0.3f - threshold * 0.2f).coerceAtLeast(0f)
                    spinner.alpha = (distance / threshold).coerceIn(0.25f, 1f)
                    spinner.visibility = View.VISIBLE
                    return true
                }
                view?.onTouchEvent(event)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (pulling) {
                    pulling = false
                    if (event.actionMasked == MotionEvent.ACTION_UP && distance >= threshold) {
                        setRefreshing(true)
                        onRefresh?.invoke()
                    } else {
                        resetPull()
                    }
                    return true
                }
                view?.onTouchEvent(event)
                return true
            }
            else -> {
                view?.onTouchEvent(event)
                return true
            }
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(refreshTimeout)
        resetPull()
        super.onDetachedFromWindow()
    }
}
