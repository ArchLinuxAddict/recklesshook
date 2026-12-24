package com.reckless.chessmodule.overlay

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import kotlin.math.max
import kotlin.math.sqrt

/** Corner of the board where the evaluation badge is drawn. */
enum class BadgeCorner { TOP_LEFT, TOP_RIGHT }

/**
 * Immutable snapshot of what the overlay should show.
 *
 * @property arrows UCI moves to draw, best first. Only the first three are used; index 0 is drawn
 *   as PV1 (full opacity, full-size head), indexes 1 and 2 as PV2/PV3 (thinner, lower alpha,
 *   smaller head). Pass the first move of each MultiPV line, not every move of one PV.
 * @property score raw engine score from the side-to-move's point of view, or `null` to hide the badge.
 * @property scorePerspective display point of view; White-perspective by default.
 * @property sideToMove side to move in the analysed position, needed when [scorePerspective] is
 *   [EvalPerspective.WHITE].
 * @property depth search depth, shown in the optional badge detail line and thinking status.
 * @property nps nodes per second, shown in the optional badge detail line and thinking status.
 * @property thinking true while the engine is searching; shows the status pill when enabled.
 * @property engineOff hides the eval badge and shows `"Engine off"` in the status pill when status
 *   display is enabled.
 * @property statusText optional override for the thinking status text; [engineOff] still wins.
 */
data class OverlayAnalysis(
    val arrows: List<String> = emptyList(),
    val score: EngineScore? = null,
    val scorePerspective: EvalPerspective = EvalPerspective.WHITE,
    val sideToMove: Side = Side.WHITE,
    val depth: Int? = null,
    val nps: Long? = null,
    val thinking: Boolean = false,
    val engineOff: Boolean = false,
    val statusText: String? = null
)

/**
 * Canvas-only overlay renderer used by both [BoardOverlayView] and direct canvas hooks.
 *
 * The renderer never references a [android.view.View], never posts, and never invalidates: every
 * method must be called on the main/UI thread and the caller is responsible for triggering a
 * redraw. It owns reusable paints, paths, text metrics and layout rects, and caches the last
 * rendered inputs so repeated [draw] calls with unchanged arguments only issue draw calls.
 *
 * [draw] works in the canvas's own coordinate space. For a board-local `dispatchDraw` hook:
 *
 * ```kotlin
 * val renderer = BoardCanvasRenderer(density, scaledDensity)
 * // ... inside the after-hook:
 * val w = board.width
 * val h = board.height
 * if (w > 0 && h > 0) {
 *     val rect = BoardRect(0f, 0f, w.toFloat(), h.toFloat())
 *     renderer.draw(canvas, w, h, rect, flipped, analysis)
 * }
 * ```
 *
 * The same defaults as [BoardOverlayView] apply: PV1 is green `#CC00E676`, PV2 amber `#B3FFC107`,
 * PV3 orange `#99FF7043`; the eval badge sits 4dp inside boardRect's top-right corner; the status
 * pill uses the top-left corner; the vertical eval bar is drawn inside the board's left edge;
 * secondary arrows, status and the eval bar are on; badge detail is off.
 *
 * @param density display density in px/dp, used for dp-based padding, margins and radii.
 * @param scaledDensity px/sp factor, used for all text sizes.
 */
class BoardCanvasRenderer(
    density: Float,
    scaledDensity: Float
) {
    private val density: Float = density
    private val scaledDensity: Float = scaledDensity

    private val badgePadH = dp(8f)
    private val badgePadV = dp(5f)
    private val badgeMargin = dp(4f)
    private val badgeRadius = dp(6f)
    private val badgeLineGap = dp(1f)
    private val badgeMinWidth = dp(40f)
    private val statusPadH = dp(7f)
    private val statusPadV = dp(4f)
    private val statusRadius = dp(5f)
    private val evalBarEdgeInset = dp(3f)
    private val evalBarMinWidth = dp(9f)

    private val arrowFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val arrowOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val arrowHeadOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL_AND_STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val arrowHeadFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val badgeBackgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = BADGE_BACKGROUND_COLOR
    }
    private val badgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = BADGE_STROKE_COLOR
        strokeWidth = dp(1f)
    }
    private val statusBackgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = STATUS_BACKGROUND_COLOR
    }
    private val evalTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.LEFT
    }
    private val detailTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = EVAL_DETAIL_COLOR
        typeface = Typeface.DEFAULT
        textAlign = Paint.Align.LEFT
    }
    private val statusTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = STATUS_TEXT_COLOR
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.LEFT
    }
    private val evalBarBackgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = EVAL_BAR_BACKGROUND_COLOR
    }
    private val evalBarBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = EVAL_BAR_BORDER_COLOR
        strokeWidth = dp(1f)
    }
    private val evalBarWhitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = EVAL_BAR_WHITE_COLOR
    }
    private val evalBarBlackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = EVAL_BAR_BLACK_COLOR
    }
    private val evalBarTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = EVAL_BAR_TICK_COLOR
        strokeWidth = dp(1.5f)
    }
    private val evalBarMarkerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = EVAL_BAR_MARKER_COLOR
        strokeWidth = dp(1.5f)
    }

    private var evalFontMetrics: Paint.FontMetrics = evalTextPaint.fontMetrics
    private var detailFontMetrics: Paint.FontMetrics = detailTextPaint.fontMetrics
    private var statusFontMetrics: Paint.FontMetrics = statusTextPaint.fontMetrics

    private var showArrow = true
    private var showEval = true
    private var showEvalBar = true
    private var secondaryArrows = true
    private var showStatus = true
    private var showBadgeDetail = false
    private var badgeCorner = BadgeCorner.TOP_RIGHT
    private var engineName = "Reckless"
    private var evalTextSizeSp = DEFAULT_TEXT_SIZE_SP

    private val arrowValid = BooleanArray(MAX_ARROWS)
    private val arrowColors = IntArray(MAX_ARROWS)
    private val arrowShaftWidths = FloatArray(MAX_ARROWS)
    private val arrowOutlineWidths = FloatArray(MAX_ARROWS)
    private val shaftPaths = Array(MAX_ARROWS) { Path() }
    private val headPaths = Array(MAX_ARROWS) { Path() }

    private var evalText: String? = null
    private var badgeDetailText: String? = null
    private var statusText: String? = null
    private val badgeRect = RectF()
    private val statusRect = RectF()
    private val evalBarRect = RectF()
    private val evalBarClipPath = Path()
    private var evalBarValid = false
    private var evalBarWhiteFraction = 0.5f
    private var evalBarWidth = 0f
    private var evalTextX = 0f
    private var evalTextY = 0f
    private var detailTextX = 0f
    private var detailTextY = 0f
    private var statusTextX = 0f
    private var statusTextY = 0f

    private var cachedBoardRect: BoardRect? = null
    private var cachedFlipped = false
    private var cachedAnalysis: OverlayAnalysis? = null
    private var dirty = true

    init {
        require(density.isFinite() && density > 0f) { "density must be positive" }
        require(scaledDensity.isFinite() && scaledDensity > 0f) { "scaledDensity must be positive" }
        applyTextSizes()
    }

    /** Shows or hides all arrows (PV1 and secondary). */
    fun setShowArrow(show: Boolean) {
        if (showArrow != show) {
            showArrow = show
            dirty = true
        }
    }

    /** Shows or hides the evaluation badge. */
    fun setShowEval(show: Boolean) {
        if (showEval != show) {
            showEval = show
            dirty = true
        }
    }

    /**
     * Shows or hides the vertical eval bar inside the board's left edge. Defaults to `true`; the
     * bar is still skipped when the analysis has no score, the engine is off, or the board is
     * narrower than 48dp.
     */
    fun setShowEvalBar(show: Boolean) {
        if (showEvalBar != show) {
            showEvalBar = show
            dirty = true
        }
    }

    /** Enables or disables drawing of PV2/PV3 arrows; PV1 is unaffected. */
    fun setSecondaryArrows(enabled: Boolean) {
        if (secondaryArrows != enabled) {
            secondaryArrows = enabled
            dirty = true
        }
    }

    /** Shows or hides the status pill (thinking text, custom status, or `"Engine off"`). */
    fun setShowStatus(show: Boolean) {
        if (showStatus != show) {
            showStatus = show
            dirty = true
        }
    }

    /** Enables a second, smaller line under the eval showing depth and nps. */
    fun setShowBadgeDetail(show: Boolean) {
        if (showBadgeDetail != show) {
            showBadgeDetail = show
            dirty = true
        }
    }

    /**
     * Chooses the eval badge's top corner. While the badge is visible at the top-left, the status
     * pill moves to the top-right; otherwise the status pill stays at the top-left.
     */
    fun setEvalBadgeCorner(corner: BadgeCorner) {
        if (badgeCorner != corner) {
            badgeCorner = corner
            dirty = true
        }
    }

    /** Prefix for the default thinking status, for example `"Reckless d14 · 1.2 Mn/s"`. */
    fun setEngineName(name: String?) {
        val normalized = name?.trim().orEmpty()
        if (engineName != normalized) {
            engineName = normalized
            dirty = true
        }
    }

    /**
     * Sets the eval badge's text size in sp. The detail and status text scale down from it
     * (detail: `max(8, 0.75 * size)`, status: `max(9, 0.83 * size)`).
     */
    fun setTextSizeSp(textSizeSp: Float) {
        require(textSizeSp.isFinite() && textSizeSp > 0f) { "textSizeSp must be positive" }
        if (evalTextSizeSp != textSizeSp) {
            evalTextSizeSp = textSizeSp
            applyTextSizes()
            dirty = true
        }
    }

    /**
     * Draws arrows, the eval badge and the status pill for [analysis] on [canvas].
     *
     * [boardRect] is expressed in [canvas] coordinates. In overlay mode it is the board view's
     * rect inside the full-screen overlay; in a board-local `dispatchDraw` hook it is
     * `BoardRect(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())`. Badge/status margins and
     * paddings are relative to [boardRect], and drawing is clipped to [boardRect].
     *
     * [analysis] must be treated as immutable: the renderer caches the last snapshot and only
     * rebuilds text, badge layout and arrow paths when it changes. No-op when [viewWidth] or
     * [viewHeight] is non-positive, or [boardRect] is invalid.
     */
    fun draw(
        canvas: Canvas,
        viewWidth: Int,
        viewHeight: Int,
        boardRect: BoardRect,
        flipped: Boolean,
        analysis: OverlayAnalysis
    ) {
        if (viewWidth <= 0 || viewHeight <= 0 || !boardRect.isValid || boardRect.squareSize <= 0f) return

        if (dirty || cachedBoardRect != boardRect || cachedFlipped != flipped || cachedAnalysis != analysis) {
            cachedBoardRect = boardRect
            cachedFlipped = flipped
            cachedAnalysis = analysis
            rebuild(boardRect, flipped, analysis)
            dirty = false
        }

        val hasEval = showEval && !badgeRect.isEmpty
        val hasStatus = !statusRect.isEmpty
        val hasEvalBar = showEvalBar && evalBarValid
        if (!showArrow && !hasEval && !hasStatus && !hasEvalBar) return

        canvas.save()
        try {
            canvas.clipRect(boardRect.left, boardRect.top, boardRect.right, boardRect.bottom)
            if (showArrow) drawArrows(canvas)
            if (hasEvalBar) drawEvalBar(canvas)
            if (hasEval) drawEvalBadge(canvas)
            if (hasStatus) drawStatus(canvas)
        } finally {
            canvas.restore()
        }
    }

    private fun drawArrows(canvas: Canvas) {
        for (index in MAX_ARROWS - 1 downTo 0) {
            if (!arrowValid[index]) continue
            if (index > 0 && !secondaryArrows) continue

            val shaft = shaftPaths[index]
            val head = headPaths[index]
            val color = arrowColors[index]
            val shaftWidth = arrowShaftWidths[index]
            val outlineWidth = arrowOutlineWidths[index]
            val outlineColor = if (index == 0) OUTLINE_PRIMARY_COLOR else OUTLINE_SECONDARY_COLOR

            arrowOutlinePaint.color = outlineColor
            arrowOutlinePaint.strokeWidth = shaftWidth + outlineWidth * 2f
            canvas.drawPath(shaft, arrowOutlinePaint)

            arrowHeadOutlinePaint.color = outlineColor
            arrowHeadOutlinePaint.strokeWidth = outlineWidth * 2f
            canvas.drawPath(head, arrowHeadOutlinePaint)

            arrowHeadFillPaint.color = color
            canvas.drawPath(head, arrowHeadFillPaint)

            arrowFillPaint.color = color
            arrowFillPaint.strokeWidth = shaftWidth
            canvas.drawPath(shaft, arrowFillPaint)
        }
    }

    private fun drawEvalBar(canvas: Canvas) {
        if (!evalBarValid) return
        val rect = evalBarRect
        val radius = evalBarWidth / 2f
        canvas.drawRoundRect(rect, radius, radius, evalBarBackgroundPaint)

        val height = rect.height()
        val whiteHeight = height * evalBarWhiteFraction
        val boundaryY = rect.bottom - whiteHeight

        canvas.save()
        try {
            evalBarClipPath.reset()
            evalBarClipPath.addRoundRect(rect, radius, radius, Path.Direction.CW)
            canvas.clipPath(evalBarClipPath)
            canvas.drawRect(rect.left, rect.top, rect.right, boundaryY, evalBarBlackPaint)
            canvas.drawRect(rect.left, boundaryY, rect.right, rect.bottom, evalBarWhitePaint)
            val midY = rect.top + height / 2f
            canvas.drawLine(rect.left, midY, rect.right, midY, evalBarTickPaint)
            canvas.drawLine(rect.left, boundaryY, rect.right, boundaryY, evalBarMarkerPaint)
        } finally {
            canvas.restore()
        }
        canvas.drawRoundRect(rect, radius, radius, evalBarBorderPaint)
    }

    private fun drawEvalBadge(canvas: Canvas) {
        val text = evalText ?: return
        canvas.drawRoundRect(badgeRect, badgeRadius, badgeRadius, badgeBackgroundPaint)
        canvas.drawRoundRect(badgeRect, badgeRadius, badgeRadius, badgeStrokePaint)
        canvas.drawText(text, evalTextX, evalTextY, evalTextPaint)
        val detail = badgeDetailText
        if (detail != null) {
            canvas.drawText(detail, detailTextX, detailTextY, detailTextPaint)
        }
    }

    private fun drawStatus(canvas: Canvas) {
        val text = statusText ?: return
        canvas.drawRoundRect(statusRect, statusRadius, statusRadius, statusBackgroundPaint)
        canvas.drawText(text, statusTextX, statusTextY, statusTextPaint)
    }

    private fun rebuild(board: BoardRect, flipped: Boolean, analysis: OverlayAnalysis) {
        rebuildArrows(board, flipped, analysis.arrows)
        rebuildEvalBar(board, analysis)
        rebuildTextAndLayout(board, analysis)
    }

    private fun rebuildEvalBar(board: BoardRect, current: OverlayAnalysis) {
        evalBarValid = false
        evalBarRect.setEmpty()
        if (!showEvalBar || current.engineOff) return
        val score = current.score ?: return
        if (!board.isValid || board.squareSize <= 0f) return
        if (board.width < dp(48f)) return

        val square = board.squareSize
        val width = minOf(max(evalBarMinWidth, square * 0.08f), square * 0.12f)
        if (width <= 0f) return
        val left = board.left + evalBarEdgeInset
        val top = board.top + evalBarEdgeInset
        val right = left + width
        val bottom = board.bottom - evalBarEdgeInset
        if (right <= left || bottom <= top) return

        evalBarWidth = width
        evalBarRect.set(left, top, right, bottom)
        evalBarWhiteFraction = ScoreFormat.evalBarFraction(
            score, current.sideToMove, current.scorePerspective
        ).coerceIn(EVAL_BAR_MIN_FRACTION, EVAL_BAR_MAX_FRACTION)
        evalBarValid = true
    }

    private fun rebuildArrows(board: BoardRect, flipped: Boolean, arrows: List<String>) {
        for (index in 0 until MAX_ARROWS) {
            arrowValid[index] = false
            shaftPaths[index].reset()
            headPaths[index].reset()
        }
        if (!showArrow) return

        val square = board.squareSize
        if (!board.isValid || square <= 0f) return

        for (index in 0 until minOf(MAX_ARROWS, arrows.size)) {
            val move = BoardGeometry.parseUci(arrows[index]) ?: continue
            val primary = index == 0
            val endpoints = BoardGeometry.arrowEndpoints(
                board = board,
                fromSquare = move.from,
                toSquare = move.to,
                flipped = flipped,
                startInsetSquares = if (primary) ArrowStyle.PRIMARY_START_INSET else ArrowStyle.SECONDARY_START_INSET,
                endInsetSquares = ArrowStyle.END_INSET
            ) ?: continue

            val dx = endpoints.end.x - endpoints.start.x
            val dy = endpoints.end.y - endpoints.start.y
            val length = sqrt(dx * dx + dy * dy)
            if (length <= 1e-4f) continue

            val ux = dx / length
            val uy = dy / length
            val px = -uy
            val py = ux
            val shaftWidth = if (primary) {
                max(dp(3.5f), square * ArrowStyle.PRIMARY_SHAFT_WIDTH)
            } else {
                max(dp(2.2f), square * ArrowStyle.SECONDARY_SHAFT_WIDTH)
            }
            val outlineWidth = if (primary) {
                minOf(max(dp(1.3f), square * 0.022f), square * ArrowStyle.MAX_OUTLINE_WIDTH)
            } else {
                minOf(max(dp(1.0f), square * 0.016f), square * ArrowStyle.MAX_OUTLINE_WIDTH)
            }
            val headLength = square * if (primary) ArrowStyle.PRIMARY_HEAD_LENGTH else ArrowStyle.SECONDARY_HEAD_LENGTH
            val headHalfWidth = square * if (primary) ArrowStyle.PRIMARY_HEAD_HALF_WIDTH else ArrowStyle.SECONDARY_HEAD_HALF_WIDTH

            val baseX = endpoints.end.x - ux * headLength
            val baseY = endpoints.end.y - uy * headLength

            val shaft = shaftPaths[index]
            shaft.reset()
            shaft.moveTo(endpoints.start.x, endpoints.start.y)
            shaft.lineTo(baseX, baseY)

            val head = headPaths[index]
            head.reset()
            head.moveTo(endpoints.end.x, endpoints.end.y)
            head.lineTo(baseX + px * headHalfWidth, baseY + py * headHalfWidth)
            head.lineTo(baseX - px * headHalfWidth, baseY - py * headHalfWidth)
            head.close()

            arrowColors[index] = ARROW_COLORS[index]
            arrowShaftWidths[index] = shaftWidth
            arrowOutlineWidths[index] = outlineWidth
            arrowValid[index] = true
        }
    }

    private fun rebuildTextAndLayout(board: BoardRect, current: OverlayAnalysis) {
        val badgeAllowed = showEval && !current.engineOff
        evalText = if (badgeAllowed) {
            current.score?.let { ScoreFormat.format(it, current.scorePerspective, current.sideToMove) }
        } else {
            null
        }
        badgeDetailText = if (evalText != null) {
            formatDepthAndNps(current.depth, current.nps)?.takeIf { showBadgeDetail }
        } else {
            null
        }
        statusText = computeStatusText(current)
        layoutBadge(board)
        layoutStatus(board)
    }

    private fun computeStatusText(current: OverlayAnalysis): String? {
        if (!showStatus) return null
        if (current.engineOff) return "Engine off"

        val custom = current.statusText?.trim()
        if (!custom.isNullOrEmpty()) return custom
        if (!current.thinking) return null

        val detail = formatDepthAndNps(current.depth, current.nps)
        return when {
            engineName.isNotEmpty() && detail != null -> "$engineName $detail"
            engineName.isNotEmpty() -> "$engineName thinking"
            detail != null -> detail
            else -> "Thinking"
        }
    }

    private fun formatDepthAndNps(depth: Int?, nps: Long?): String? {
        val shownDepth = depth?.takeIf { it > 0 }
        val shownNps = nps?.takeIf { it > 0L }
        if (shownDepth == null && shownNps == null) return null
        val text = StringBuilder()
        if (shownDepth != null) text.append('d').append(shownDepth)
        if (shownNps != null) {
            if (text.isNotEmpty()) text.append(" · ")
            text.append(ScoreFormat.formatNps(shownNps))
        }
        return text.toString()
    }

    private fun layoutBadge(board: BoardRect) {
        badgeRect.setEmpty()
        val text = evalText ?: return
        if (!board.isValid) return

        val evalWidth = evalTextPaint.measureText(text)
        val detail = badgeDetailText
        val detailWidth = if (detail != null) detailTextPaint.measureText(detail) else 0f
        val width = max(badgeMinWidth, max(evalWidth, detailWidth) + badgePadH * 2f)

        val firstLineHeight = evalFontMetrics.descent - evalFontMetrics.ascent
        val secondLineHeight = if (detail != null) {
            badgeLineGap + (detailFontMetrics.descent - detailFontMetrics.ascent)
        } else {
            0f
        }
        val height = firstLineHeight + secondLineHeight + badgePadV * 2f

        val left = if (badgeCorner == BadgeCorner.TOP_LEFT) {
            board.left + leftContentOffset()
        } else {
            board.right - badgeMargin - width
        }
        val top = board.top + badgeMargin
        badgeRect.set(left, top, left + width, top + height)

        evalTextX = left + (width - evalWidth) / 2f
        evalTextY = top + badgePadV - evalFontMetrics.ascent
        if (detail != null) {
            detailTextX = left + (width - detailWidth) / 2f
            detailTextY = top + badgePadV + firstLineHeight + badgeLineGap - detailFontMetrics.ascent
        }
    }

    private fun layoutStatus(board: BoardRect) {
        statusRect.setEmpty()
        val text = statusText ?: return
        if (!board.isValid) return

        val width = statusTextPaint.measureText(text) + statusPadH * 2f
        val height = statusFontMetrics.descent - statusFontMetrics.ascent + statusPadV * 2f
        val badgeOnLeft = !badgeRect.isEmpty && badgeCorner == BadgeCorner.TOP_LEFT
        val left = if (badgeOnLeft) {
            board.right - badgeMargin - width
        } else {
            board.left + leftContentOffset()
        }
        val top = board.top + badgeMargin
        statusRect.set(left, top, left + width, top + height)
        statusTextX = left + statusPadH
        statusTextY = top + statusPadV - statusFontMetrics.ascent
    }

    private fun leftContentOffset(): Float {
        if (!showEvalBar || !evalBarValid || evalBarRect.isEmpty) return badgeMargin
        return evalBarEdgeInset + evalBarWidth + badgeMargin
    }

    private fun applyTextSizes() {
        evalTextPaint.textSize = evalTextSizeSp * scaledDensity
        detailTextPaint.textSize = max(8f, evalTextSizeSp * 0.75f) * scaledDensity
        statusTextPaint.textSize = max(9f, evalTextSizeSp * 0.83f) * scaledDensity
        evalFontMetrics = evalTextPaint.fontMetrics
        detailFontMetrics = detailTextPaint.fontMetrics
        statusFontMetrics = statusTextPaint.fontMetrics
    }

    private fun dp(value: Float): Float = value * density

    private companion object {
        const val DEFAULT_TEXT_SIZE_SP = 12f
        const val MAX_ARROWS = 3
        const val EVAL_BAR_MIN_FRACTION = 0.01f
        const val EVAL_BAR_MAX_FRACTION = 0.99f

        val ARROW_COLORS = intArrayOf(
            0xCC00E676.toInt(),
            0xB3FFC107.toInt(),
            0x99FF7043.toInt()
        )
        val OUTLINE_PRIMARY_COLOR = 0xB3000000.toInt()
        val OUTLINE_SECONDARY_COLOR = 0x80000000.toInt()
        val BADGE_BACKGROUND_COLOR = 0xCC111111.toInt()
        val BADGE_STROKE_COLOR = 0x40FFFFFF.toInt()
        val STATUS_BACKGROUND_COLOR = 0xB3000000.toInt()
        val EVAL_DETAIL_COLOR = 0xCCFFFFFF.toInt()
        val STATUS_TEXT_COLOR = 0xE6FFFFFF.toInt()
        val EVAL_BAR_BACKGROUND_COLOR = 0xB3000000.toInt()
        val EVAL_BAR_BORDER_COLOR = 0x40FFFFFF.toInt()
        val EVAL_BAR_WHITE_COLOR = 0xFFF2F2F2.toInt()
        val EVAL_BAR_BLACK_COLOR = 0xFF1C1C1C.toInt()
        val EVAL_BAR_TICK_COLOR = 0x66FFFFFF.toInt()
        val EVAL_BAR_MARKER_COLOR = 0xFFFFFFFF.toInt()
    }
}
