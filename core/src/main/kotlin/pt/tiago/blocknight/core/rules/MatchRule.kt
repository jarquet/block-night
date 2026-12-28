package pt.tiago.blocknight.core.rules

import kotlin.math.abs
import kotlin.math.log10
import pt.tiago.blocknight.core.model.PieceType
import pt.tiago.blocknight.core.random.SplitMix64

/**
 * Player vs Adversary (API build only): how one match is played. The Player wins by placing [cap] pieces, the
 * Adversary by making it top out first. After each lock the Adversary gives the odds of the seven shapes and the
 * game draws the piece from them. [dial] is the one setting: how far the odds may move from 1 in 7. The agent
 * applies it (odds proportional to exp(value / dial)): larger is closer to random.
 */
data class MatchRules(val cap: Int, val dial: Double)

/**
 * The drawn pieces (shapes 0..6 in [PieceType] order), oldest first, at most [MatchRule.WINDOW]: both networks see
 * them. [since]: pieces since each shape last came; [run]: how long the current run of one shape is.
 */
data class MatchHistory(
    val picks: List<Int> = emptyList(),
    val since: List<Int> = List(MatchRule.SHAPES) { 0 },
    val run: Int = 0,
)

/**
 * A match in play. [queue] holds the pieces already dealt and not yet spawned: one (Next) while a piece falls.
 * After a lock the second one is open until the agent sends its odds. [waited]: ticks the spawn has waited for them.
 * [evidence]: log10 of how much likelier the drawn pieces are under the odds given than from a random dealer.
 */
data class MatchState(
    val history: MatchHistory,
    val queue: List<PieceType>,
    val waited: Int = 0,
    val fallbacks: Int = 0,
    val evidence: Double = 0.0,
)

object MatchRule {
    const val SHAPES = 7
    const val WINDOW = 280

    /** The shape drawn from [odds] for queue position [position]: it depends only on the seed, the position and the odds. */
    fun draw(seed: Long, position: Int, odds: List<Double>): Int {
        // Not the stream of the bags, which starts from mix(seed + bag * GOLDEN_GAMMA).
        val bits = SplitMix64.mix(SplitMix64.mix(seed xor 0x4F444453L) + position * SplitMix64.GOLDEN_GAMMA) ushr 11
        var left = bits * (1.0 / (1L shl 53)) * odds.sum()
        for (s in 0 until SHAPES) {
            left -= odds[s]
            if (left < 0) return s
        }
        return odds.indices.last { odds[it] > 0 }
    }

    /** Seven chances that add up to 1. */
    fun valid(odds: List<Double>) = odds.size == SHAPES && odds.all { it.isFinite() && it >= 0 } && abs(odds.sum() - 1) < 1e-3

    fun evidence(odds: List<Double>, shape: Int): Double = log10(odds[shape] / odds.sum() * SHAPES)

    fun record(h: MatchHistory, shape: Int) = MatchHistory(
        picks = (if (h.picks.size >= WINDOW) h.picks.subList(1, h.picks.size) else h.picks).plus(shape),
        since = List(SHAPES) { if (it == shape) 0 else h.since[it] + 1 },
        run = if (h.picks.isNotEmpty() && h.picks.last() == shape) h.run + 1 else 1,
    )
}
