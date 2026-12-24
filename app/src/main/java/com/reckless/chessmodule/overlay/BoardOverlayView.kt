package com.reckless.chessmodule.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout

/**
 * Transparent, touch-through overlay [View] that draws up to three engine arrows, an evaluation
 * badge and an optional engine status pill on top of a chess board.
 *
 * Rendering is delegated to [BoardCanvasRenderer]; this view owns only the thread-safe state and
 * invalidation plumbing. The same [OverlayAnalysis] and [BadgeCorner] types drive both this view
 * and direct [BoardCanvasRenderer.draw] calls in a host's `dispatchDraw` hook.
 *
 * Coordinates passed to [setBoardRect] are in this view's pixel space. Attach it as the topmost
 * child of the activity's root [FrameLayout] with [createLayoutParams] (`MATCH_PARENT` x
 * `MATCH_PARENT`), then report the board view's bounds in overlay coordinates:
 *
 * ```kotlin
 * val overlay = BoardOverlayView(activity)
 * root.addView(overlay, BoardOverlayView.createLayoutParams())
 * overlay.setBoardRect(left, top, right, bottom, flipped = false)
 * overlay.setAnalysis(OverlayAnalysis(arrows = listOf("e2e4"), score = EngineScore.Centipawns(35)))
 * ```
 *
 * [setBoardRect], [setAnalysis] and [clear] are safe to call from any thread: state changes are
 * marshalled to the main looper before drawing. Drawing happens only on the main thread, where
 * pending settings are synced into the renderer before [BoardCanvasRenderer.draw] runs.
 *
 * Visual defaults: the eval badge sits inside the board's top-right corner (4dp margin, see
 * [setEvalBadgeCorner]); the status pill uses the top-left corner while the badge is on the right,
 * offset to the right of the vertical eval bar when the bar is visible. The eval bar is drawn
 * inside the board's left edge (3dp inset). PV1 is green `#CC00E676`, PV2 amber `#B3FFC107`, PV3
 * orange `#99FF7043`, all with a dark outline. Arrow trims and head sizes are proportional to the
 * square size, keeping the whole head (including its outline) inside the destination square.
 * Secondary arrows, the status pill and the eval bar are shown by default; the badge's depth/nps
 * detail line is off by default.
 */
class BoardOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val scaledDensity = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_SP, 1f, resources.displayMetrics
    )
    private val renderer = BoardCanvasRenderer(density, scaledDensity)

    private var boardRect = BoardRect(0f, 0f, 0f, 0f)
    private var boardFlipped = false
    private var analysis = OverlayAnalysis()

    private var showArrow = true
    private var showEval = true
    private var showEvalBar = true
    private var secondaryArrows = true
    private var showStatus = true
    private var showBadgeDetail = false
    private var badgeCorner = BadgeCorner.TOP_RIGHT
    private var engineName = "Reckless"
    private var evalTextSizeSp = DEFAULT_TEXT_SIZE_SP
    private var rendererSyncNeeded = true

    private val mainHandler: Handler by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        Handler(Looper.getMainLooper())
    }

    init {
        setBackgroundColor(Color.TRANSPARENT)
        isClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setWillNotDraw(false)
    }

    /**
     * Reports the board bounds in overlay pixel coordinates and its orientation.
     *
     * @param flipped true when Black is at the bottom of the screen.
     */
    fun setBoardRect(left: Float, top: Float, right: Float, bottom: Float, flipped: Boolean) {
        runOnMain {
            boardRect = BoardRect(left, top, right, bottom)
            boardFlipped = flipped
        }
    }

    /** Convenience overload of [setBoardRect] that copies [rect] immediately. */
    fun setBoardRect(rect: Rect, flipped: Boolean) {
        setBoardRect(
            rect.left.toFloat(),
            rect.top.toFloat(),
            rect.right.toFloat(),
            rect.bottom.toFloat(),
            flipped
        )
    }

    /**
     * Replaces the current analysis snapshot. The arrow list is copied and truncated to three
     * entries immediately, so the caller may reuse its list. Safe to call from any thread.
     */
    fun setAnalysis(analysis: OverlayAnalysis) {
        val snapshot = analysis.copy(arrows = analysis.arrows.take(MAX_ARROWS).toList())
        runOnMain {
            this.analysis = snapshot
        }
    }

    /** Clears arrows, evaluation and status. Safe to call from any thread. */
    fun clear() {
        runOnMain {
            analysis = OverlayAnalysis()
        }
    }

    /** Shows or hides all arrows (PV1 and secondary). */
    fun setShowArrow(show: Boolean) {
        runOnMain {
            showArrow = show
            rendererSyncNeeded = true
        }
    }

    /** Shows or hides the evaluation badge. */
    fun setShowEval(show: Boolean) {
        runOnMain {
            showEval = show
            rendererSyncNeeded = true
        }
    }

    /**
     * Shows or hides the vertical eval bar inside the board's left edge. Defaults to `true`; the
     * bar is still skipped when the analysis has no score, the engine is off, or the board is
     * narrower than 48dp.
     */
    fun setShowEvalBar(show: Boolean) {
        runOnMain {
            showEvalBar = show
            rendererSyncNeeded = true
        }
    }

    /** Enables or disables drawing of PV2/PV3 arrows; PV1 is unaffected. */
    fun setSecondaryArrows(enabled: Boolean) {
        runOnMain {
            secondaryArrows = enabled
            rendererSyncNeeded = true
        }
    }

    /** Shows or hides the status pill (thinking text, custom status, or `"Engine off"`). */
    fun setShowStatus(show: Boolean) {
        runOnMain {
            showStatus = show
            rendererSyncNeeded = true
        }
    }

    /** Enables a second, smaller line under the eval showing depth and nps. */
    fun setShowBadgeDetail(show: Boolean) {
        runOnMain {
            showBadgeDetail = show
            rendererSyncNeeded = true
        }
    }

    /**
     * Chooses the eval badge's top corner. While the badge is visible at the top-left, the status
     * pill moves to the top-right; otherwise the status pill stays at the top-left.
     */
    fun setEvalBadgeCorner(corner: BadgeCorner) {
        runOnMain {
            badgeCorner = corner
            rendererSyncNeeded = true
        }
    }

    /** Prefix for the default thinking status, for example `"Reckless d14 · 1.2 Mn/s"`. */
    fun setEngineName(name: String?) {
        runOnMain {
            engineName = name?.trim().orEmpty()
            rendererSyncNeeded = true
        }
    }

    /**
     * Sets the eval badge's text size in sp. The detail and status text scale down from it
     * (detail: `max(8, 0.75 * size)`, status: `max(9, 0.83 * size)`).
     */
    fun setTextSizeSp(textSizeSp: Float) {
        require(textSizeSp.isFinite() && textSizeSp > 0f) { "textSizeSp must be positive" }
        runOnMain {
            evalTextSizeSp = textSizeSp
            rendererSyncNeeded = true
        }
    }

    /** The overlay never consumes touches; returns false so events fall through to the board. */
    override fun onTouchEvent(event: MotionEvent?): Boolean = false

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (rendererSyncNeeded) {
            syncRendererSettings()
            rendererSyncNeeded = false
        }
        renderer.draw(canvas, width, height, boardRect, boardFlipped, analysis)
    }

    private fun syncRendererSettings() {
        renderer.setShowArrow(showArrow)
        renderer.setShowEval(showEval)
        renderer.setShowEvalBar(showEvalBar)
        renderer.setSecondaryArrows(secondaryArrows)
        renderer.setShowStatus(showStatus)
        renderer.setShowBadgeDetail(showBadgeDetail)
        renderer.setEvalBadgeCorner(badgeCorner)
        renderer.setEngineName(engineName)
        renderer.setTextSizeSp(evalTextSizeSp)
    }

    private fun runOnMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
            postInvalidateOnAnimation()
        } else {
            mainHandler.post {
                action()
                postInvalidateOnAnimation()
            }
        }
    }

    companion object {
        /** Default eval badge text size in sp; detail and status text scale down from it. */
        const val DEFAULT_TEXT_SIZE_SP = 12f

        private const val MAX_ARROWS = 3

        /**
         * Layout params for adding the overlay to a [FrameLayout] root:
         * `MATCH_PARENT` width and height so it covers the whole activity content area.
         */
        @JvmStatic
        fun createLayoutParams(): FrameLayout.LayoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
    }
}
