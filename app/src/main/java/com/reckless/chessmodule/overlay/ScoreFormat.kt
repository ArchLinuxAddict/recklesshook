package com.reckless.chessmodule.overlay

/** Side to move, used to convert between engine (side-to-move) and White-perspective scores. */
enum class Side { WHITE, BLACK }

/** Which point of view an evaluation should be displayed from. */
enum class EvalPerspective {
    /** Positive values mean White is better. */
    WHITE,

    /** Positive values mean the side to move is better (the raw UCI engine convention). */
    SIDE_TO_MOVE
}

/**
 * An engine evaluation in UCI terms.
 *
 * [Centipawns] holds pawns * 100. [Mate] holds the number of moves to mate: positive means the
 * side to move delivers mate, negative means the side to move gets mated.
 */
sealed class EngineScore {
    data class Centipawns(val cp: Int) : EngineScore()
    data class Mate(val moves: Int) : EngineScore()

    /** Returns the same score from the opposite side's point of view. */
    fun negated(): EngineScore = when (this) {
        is Centipawns -> Centipawns(-cp)
        is Mate -> Mate(-moves)
    }
}

/**
 * Locale-independent formatting and perspective conversion for engine scores and speeds.
 *
 * UCI `score cp` / `score mate` values are always from the side-to-move's point of view. Use
 * [format] with [EvalPerspective.WHITE] and the current [Side] to show a conventional White-POV
 * evaluation, or with [EvalPerspective.SIDE_TO_MOVE] to show the raw engine value.
 */
object ScoreFormat {
    /** Formats centipawns, for example `35 -> "+0.35"`, `-120 -> "-1.20"`, `0 -> "0.00"`. */
    fun formatCp(cp: Int): String {
        val value = cp.toLong()
        val magnitude = if (value < 0L) -value else value
        val sign = when {
            value > 0L -> "+"
            value < 0L -> "-"
            else -> ""
        }
        val whole = magnitude / 100L
        val fraction = (magnitude % 100L).toString().padStart(2, '0')
        return "$sign$whole.$fraction"
    }

    /** Formats a mate distance, for example `5 -> "M5"`, `-3 -> "M-3"`, `0 -> "M0"`. */
    fun formatMate(moves: Int): String = "M$moves"

    /** Converts a UCI score from the side-to-move's view to White's view. */
    fun toWhitePerspective(score: EngineScore, sideToMove: Side): EngineScore =
        if (sideToMove == Side.BLACK) score.negated() else score

    /** Converts a White-perspective score to the side-to-move's view. */
    fun toSideToMovePerspective(whiteScore: EngineScore, sideToMove: Side): EngineScore =
        if (sideToMove == Side.BLACK) whiteScore.negated() else whiteScore

    /**
     * Formats a UCI score (side-to-move perspective) for display.
     *
     * @param score raw engine score, from the side-to-move's point of view.
     * @param perspective requested display point of view; defaults to White's.
     * @param sideToMove which side is to move in the analysed position.
     */
    fun format(
        score: EngineScore,
        perspective: EvalPerspective = EvalPerspective.WHITE,
        sideToMove: Side = Side.WHITE
    ): String {
        val displayScore = when (perspective) {
            EvalPerspective.SIDE_TO_MOVE -> score
            EvalPerspective.WHITE -> toWhitePerspective(score, sideToMove)
        }
        return when (displayScore) {
            is EngineScore.Centipawns -> formatCp(displayScore.cp)
            is EngineScore.Mate -> formatMate(displayScore.moves)
        }
    }

    /** Formats a score already expressed from White's point of view. */
    fun formatWhitePov(whiteScore: EngineScore): String = format(whiteScore, EvalPerspective.WHITE, Side.WHITE)

    /**
     * Returns White's expected score fraction in `0f..1f` (`1f` = White winning, `0f` = Black
     * winning) for an eval bar.
     *
     * The raw UCI [score] is first converted to White's point of view using [sideToMove] (the
     * same normalization as [format] with [EvalPerspective.WHITE]). Centipawn scores use the
     * standard logistic `1 / (1 + 10^(-cpWhite / 400))` without clamping; callers should clamp
     * the returned fraction when drawing if they want to keep a visible sliver at the edges.
     * Mate scores return `1f` when White delivers mate, `0f` when White is mated and `0.5f` for
     * a zero-distance mate. A `null` score returns the neutral `0.5f`.
     *
     * [perspective] is accepted for symmetry with [format]; the returned fraction is always
     * White-normalized, so the parameter does not change the result.
     */
    fun evalBarFraction(
        score: EngineScore?,
        sideToMove: Side,
        perspective: EvalPerspective = EvalPerspective.WHITE
    ): Float {
        if (score == null) return 0.5f
        val whiteScore = toWhitePerspective(score, sideToMove)
        return when (whiteScore) {
            is EngineScore.Centipawns -> {
                val exponent = -whiteScore.cp.toDouble() / 400.0
                (1.0 / (1.0 + Math.pow(10.0, exponent))).toFloat()
            }
            is EngineScore.Mate -> when {
                whiteScore.moves > 0 -> 1f
                whiteScore.moves < 0 -> 0f
                else -> 0.5f
            }
        }
    }

    /**
     * Formats nodes per second compactly, for example `1_200_000 -> "1.2 Mn/s"` and
     * `950_000 -> "950.0 kn/s"`. Negative values are treated as zero.
     */
    fun formatNps(nps: Long): String {
        val value = if (nps < 0L) 0L else nps
        if (value < 1_000L) return "$value n/s"
        if (value < 1_000_000L) {
            val tenthsKn = (value + 50L) / 100L
            if (tenthsKn >= 10_000L) return formatTenths(tenthsKn / 1_000L, "Mn/s")
            return formatTenths(tenthsKn, "kn/s")
        }
        val tenthsMn = (value + 50_000L) / 100_000L
        return formatTenths(tenthsMn, "Mn/s")
    }

    private fun formatTenths(tenths: Long, unit: String): String {
        val whole = tenths / 10L
        val decimal = tenths % 10L
        return "$whole.$decimal $unit"
    }
}
