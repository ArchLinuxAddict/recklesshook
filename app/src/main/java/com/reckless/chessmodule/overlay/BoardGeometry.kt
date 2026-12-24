package com.reckless.chessmodule.overlay

/**
 * A point in overlay/window coordinates, in pixels.
 */
data class BoardPoint(val x: Float, val y: Float)

/**
 * Pixel bounds of the chess board in overlay/window coordinates.
 *
 * If the rect is not perfectly square, geometry is computed for the largest centered 8x8 grid
 * that fits inside it, using [squareSize] as the square edge length.
 */
data class BoardRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val isValid: Boolean get() = right > left && bottom > top

    /** Edge length of one square in pixels, or `0f` for an invalid rect. */
    val squareSize: Float get() = if (isValid) minOf(width, height) / 8f else 0f

    /** Left edge of the (possibly centered) 8x8 grid. */
    val gridLeft: Float get() = left + (width - squareSize * 8f) / 2f

    /** Top edge of the (possibly centered) 8x8 grid. */
    val gridTop: Float get() = top + (height - squareSize * 8f) / 2f
}

/**
 * Squares of a parsed UCI move. [from] and [to] are 0..63 with `a1 = 0`, `b1 = 1`, ..., `h8 = 63`.
 * [promotion] is the lowercase promotion piece (`q`, `r`, `b`, `n`) or `null`.
 */
data class MoveSquares(
    val from: Int,
    val to: Int,
    val promotion: Char? = null
)

/**
 * Trimmed arrow geometry for one move. [start] is where the shaft begins and [end] is the arrow tip;
 * [fromCenter] and [toCenter] are the untrimmed square centers.
 */
data class ArrowEndpoints(
    val start: BoardPoint,
    val end: BoardPoint,
    val fromCenter: BoardPoint,
    val toCenter: BoardPoint
)

/**
 * Arrow proportions shared by [BoardOverlayView] and the pure math tests. Lengths are fractions of
 * one square. Sizing the head from [END_INSET] plus these lengths keeps the whole triangle, even
 * with its outline, inside the destination square for every move direction.
 */
internal object ArrowStyle {
    const val PRIMARY_START_INSET = 0.25f
    const val SECONDARY_START_INSET = 0.28f
    const val END_INSET = 0.10f
    const val PRIMARY_SHAFT_WIDTH = 0.13f
    const val SECONDARY_SHAFT_WIDTH = 0.08f
    const val PRIMARY_HEAD_LENGTH = 0.28f
    const val PRIMARY_HEAD_HALF_WIDTH = 0.145f
    const val SECONDARY_HEAD_LENGTH = 0.22f
    const val SECONDARY_HEAD_HALF_WIDTH = 0.115f
    const val MAX_OUTLINE_WIDTH = 0.06f
}

/**
 * Pure board-to-pixel math shared by the overlay and host-independent tests.
 *
 * Square indexing is standard little-endian rank-file order: `a1 = 0`, `h1 = 7`, `a8 = 56`, `h8 = 63`.
 * When `flipped` is `true`, Black is at the bottom (the board is rotated 180 degrees).
 */
object BoardGeometry {
    /** Number of files on a board. */
    const val FILES = 8

    /** Number of ranks on a board. */
    const val RANKS = 8

    /** Number of squares on a board. */
    const val SQUARE_COUNT = 64

    /** Converts zero-based [file] (a=0..h=7) and [rank] (1=0..8=7) to a square index. */
    fun squareIndex(file: Int, rank: Int): Int {
        require(file in 0 until FILES) { "file out of range: $file" }
        require(rank in 0 until RANKS) { "rank out of range: $rank" }
        return rank * FILES + file
    }

    /** Zero-based file (a=0..h=7) of [square]. */
    fun fileOf(square: Int): Int {
        requireSquare(square)
        return square and 7
    }

    /** Zero-based rank (1=0..8=7) of [square]. */
    fun rankOf(square: Int): Int {
        requireSquare(square)
        return square ushr 3
    }

    /** Algebraic name of [square], for example `12 -> "e2"`. */
    fun squareName(square: Int): String {
        requireSquare(square)
        val file = 'a' + (square and 7)
        val rank = '1' + (square ushr 3)
        return "$file$rank"
    }

    /**
     * Parses a UCI move such as `"e2e4"` or `"e7e8q"`. Castling is ordinary king movement
     * (`"e1g1"`, `"e8c8"`). Returns `null` for malformed moves, illegal promotion characters,
     * pass moves such as `"0000"`, and null-moves where `from == to`.
     */
    fun parseUci(move: String): MoveSquares? {
        val text = move.trim().lowercase()
        if (text.length != 4 && text.length != 5) return null

        val fromFile = text[0] - 'a'
        val fromRank = text[1] - '1'
        val toFile = text[2] - 'a'
        val toRank = text[3] - '1'
        if (fromFile !in 0 until FILES || toFile !in 0 until FILES) return null
        if (fromRank !in 0 until RANKS || toRank !in 0 until RANKS) return null

        val from = squareIndex(fromFile, fromRank)
        val to = squareIndex(toFile, toRank)
        if (from == to) return null

        val promotion = if (text.length == 5) {
            val piece = text[4]
            if (piece != 'q' && piece != 'r' && piece != 'b' && piece != 'n') return null
            piece
        } else {
            null
        }
        return MoveSquares(from, to, promotion)
    }

    /** Center of [square] in overlay pixel coordinates for the given [board] and orientation. */
    fun squareCenter(board: BoardRect, square: Int, flipped: Boolean): BoardPoint {
        require(board.isValid) { "Board rect must be non-empty" }
        requireSquare(square)
        val size = board.squareSize
        val file = square and 7
        val rank = square ushr 3
        val column = if (flipped) 7 - file else file
        val row = if (flipped) rank else 7 - rank
        return BoardPoint(
            x = board.gridLeft + (column + 0.5f) * size,
            y = board.gridTop + (row + 0.5f) * size
        )
    }

    /** Center of the square at zero-based [file] and [rank] for the given [board] and orientation. */
    fun squareCenter(board: BoardRect, file: Int, rank: Int, flipped: Boolean): BoardPoint =
        squareCenter(board, squareIndex(file, rank), flipped)

    /**
     * Computes trimmed arrow endpoints from [fromSquare] to [toSquare].
     *
     * The ends are pulled back by [startInsetSquares] and [endInsetSquares] square widths. The
     * source inset leaves room for the shaft's round cap; the destination inset reserves the
     * target square's far edge and keeps the arrow tip short of the square center. Callers can
     * size the arrowhead from [ArrowEndpoints.end] back toward [ArrowEndpoints.start] so the whole
     * head fits inside the destination square.
     *
     * Insets must be non-negative. Returns `null` when the board is invalid, a square is out of
     * range, the move is a pass, or the move is too short for the requested insets.
     */
    fun arrowEndpoints(
        board: BoardRect,
        fromSquare: Int,
        toSquare: Int,
        flipped: Boolean,
        startInsetSquares: Float = 0.25f,
        endInsetSquares: Float = 0.10f
    ): ArrowEndpoints? {
        if (!board.isValid || fromSquare !in 0 until SQUARE_COUNT || toSquare !in 0 until SQUARE_COUNT) {
            return null
        }
        if (fromSquare == toSquare) return null
        require(startInsetSquares >= 0f && endInsetSquares >= 0f) {
            "Arrow insets must be non-negative"
        }

        val size = board.squareSize
        val fromCenter = squareCenter(board, fromSquare, flipped)
        val toCenter = squareCenter(board, toSquare, flipped)
        val dx = toCenter.x - fromCenter.x
        val dy = toCenter.y - fromCenter.y
        val length = kotlin.math.sqrt(dx * dx + dy * dy)
        if (length <= 0f) return null
        if (length - (startInsetSquares + endInsetSquares) * size <= 0f) return null

        val ux = dx / length
        val uy = dy / length
        return ArrowEndpoints(
            start = BoardPoint(
                fromCenter.x + ux * startInsetSquares * size,
                fromCenter.y + uy * startInsetSquares * size
            ),
            end = BoardPoint(
                toCenter.x - ux * endInsetSquares * size,
                toCenter.y - uy * endInsetSquares * size
            ),
            fromCenter = fromCenter,
            toCenter = toCenter
        )
    }

    /** Parsed-move overload of [arrowEndpoints]; returns `null` when [move] is `null`. */
    fun arrowEndpoints(
        board: BoardRect,
        move: MoveSquares?,
        flipped: Boolean,
        startInsetSquares: Float = 0.25f,
        endInsetSquares: Float = 0.10f
    ): ArrowEndpoints? {
        if (move == null) return null
        return arrowEndpoints(board, move.from, move.to, flipped, startInsetSquares, endInsetSquares)
    }

    private fun requireSquare(square: Int) {
        require(square in 0 until SQUARE_COUNT) { "Square out of range: $square" }
    }
}
