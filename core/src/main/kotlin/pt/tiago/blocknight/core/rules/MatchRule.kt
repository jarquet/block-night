package pt.tiago.blocknight.core.rules

import pt.tiago.blocknight.core.model.PieceType

/**
 * Player vs Adversary (API build only): how one match is played. The Player wins by placing [cap] pieces, the
 * Adversary by making it top out first. [limit] is the one threshold: when the last [MatchRule.WINDOW] picks
 * would be less likely than this from a truly random dealer, a pick that keeps them so costs the Adversary the
 * next [MatchRule.PENALTY_PICKS] picks. [start] is the history carried over from the match before.
 */
data class MatchRules(val cap: Int, val limit: Double, val start: MatchHistory = MatchHistory())

/**
 * The Adversary's counted picks (shapes 0..6 in [PieceType] order), oldest first, at most [MatchRule.WINDOW].
 * [since]: picks since each shape last came; [run]: how long the current run of one shape is.
 */
data class MatchHistory(
    val picks: List<Int> = emptyList(),
    val since: List<Int> = List(MatchRule.SHAPES) { 0 },
    val run: Int = 0,
    val penaltyLeft: Int = 0,
)

/**
 * A match in play. [queue] holds the pieces already dealt and not yet spawned: one (Next) while a piece falls.
 * After a lock the second one is open until the agent picks it. [waited]: ticks the spawn has waited for it.
 */
data class MatchState(
    val history: MatchHistory,
    val queue: List<PieceType>,
    val waited: Int = 0,
    val penalties: Int = 0,
    val fallbacks: Int = 0,
)

/**
 * The chance rule, a port of `ChanceRules` in blocknight-agent's sim/vectorized/chance.py, which is the source
 * of truth (ADR 0013 there). The limits are the smallest value of each feature that is too unlikely, for every
 * number of picks: match_limits.txt, written by export/export_match.py.
 */
object MatchRule {
    const val SHAPES = 7
    const val WINDOW = 280
    const val PENALTY_PICKS = 3
    private const val S = 3
    private const val Z = 4

    private val tables: Map<Double, Array<IntArray>> by lazy {
        val out = LinkedHashMap<Double, Array<IntArray>>()
        val stream = MatchRule::class.java.getResourceAsStream("/match_limits.txt") ?: error("match_limits.txt is missing")
        stream.bufferedReader().useLines { lines ->
            for (line in lines) {
                if (line.startsWith("#") || line.isBlank()) continue
                val f = line.split(' ')
                out.getOrPut(f[0].toDouble()) { Array(WINDOW + 1) { IntArray(SHAPES) } }[f[1].toInt()] =
                    IntArray(SHAPES) { f[2 + it].toInt() }
            }
        }
        out
    }

    /** The thresholds there are limits for, strictest rule (largest p) last. */
    val limits: List<Double> get() = tables.keys.sorted()

    private fun table(limit: Double) = tables[limit] ?: error("no limits for a threshold of $limit")

    /** How many tests this pick leaves too unlikely and pushes further from random. */
    private fun faults(h: MatchHistory, counts: IntArray, repeats: Int, shape: Int, table: Array<IntArray>): Int {
        val full = h.picks.size >= WINDOW
        val c = counts.copyOf()
        var reps = repeats
        if (full) {
            c[h.picks[0]]--
            if (h.picks[0] == h.picks[1]) reps--
        }
        val rarestOther = c.min()  // without this pick
        c[shape]++
        val n = minOf(h.picks.size + 1, WINDOW)
        val same = h.picks.isNotEmpty() && h.picks.last() == shape
        if (same) reps++
        val run = if (same) h.run + 1 else 1
        var wait = 0
        for (s in 0 until SHAPES) if (s != shape) wait = maxOf(wait, h.since[s] + 1)
        val most = c.max()
        val at = table[n]
        val snaky = shape == S || shape == Z
        var bad = 0
        if (c.sumOf { it * it } >= at[0] && (c[shape] - 1) * SHAPES > n - 1) bad++      // spread
        if (most >= at[1] && c[shape] == most) bad++                                    // most
        if (n - c.min() >= at[2] && c[shape] - 1 > rarestOther) bad++                   // fewest
        if (c[S] + c[Z] >= at[3] && snaky) bad++                                        // S and Z
        if (reps >= at[4] && same) bad++                                                // repeats
        if (minOf(run, n) >= at[5] && same) bad++                                       // run
        if (minOf(wait, n) >= at[6] && h.since[shape] < h.since.max()) bad++            // wait
        return bad
    }

    /** Which shapes would start a penalty now. Never all of them: the least offending picks are free. */
    fun wouldTrigger(h: MatchHistory, limit: Double): BooleanArray {
        if (h.penaltyLeft > 0) return BooleanArray(SHAPES)
        val table = table(limit)
        val counts = IntArray(SHAPES)
        for (p in h.picks) counts[p]++
        var repeats = 0
        for (i in 1 until h.picks.size) if (h.picks[i] == h.picks[i - 1]) repeats++
        val f = IntArray(SHAPES) { faults(h, counts, repeats, it, table) }
        val least = f.min()
        return BooleanArray(SHAPES) { f[it] > least }
    }

    /** The history after a pick. During a penalty the Player picks: that piece is not counted. */
    fun record(h: MatchHistory, shape: Int, limit: Double): MatchHistory {
        if (h.penaltyLeft > 0) return h.copy(penaltyLeft = h.penaltyLeft - 1)
        val started = wouldTrigger(h, limit)[shape]
        val same = h.picks.isNotEmpty() && h.picks.last() == shape
        return MatchHistory(
            picks = (if (h.picks.size >= WINDOW) h.picks.subList(1, h.picks.size) else h.picks).plus(shape),
            since = List(SHAPES) { if (it == shape) 0 else h.since[it] + 1 },
            run = if (same) h.run + 1 else 1,
            penaltyLeft = if (started) PENALTY_PICKS else 0,
        )
    }
}
