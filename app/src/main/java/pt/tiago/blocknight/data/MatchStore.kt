package pt.tiago.blocknight.data

import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import pt.tiago.blocknight.core.model.GameState
import pt.tiago.blocknight.core.model.HistorySnapshot
import pt.tiago.blocknight.core.model.Outcome
import pt.tiago.blocknight.core.rules.MatchRules

@Serializable
data class MatchTally(val player: Int = 0, val adversary: Int = 0)

/**
 * Player vs Adversary between matches: the wins at each threshold, and the Adversary's recent picks, which
 * count on into the next match (so it cannot start each one with a clean slate).
 */
@Serializable
data class MatchRecord(
    val wins: Map<String, MatchTally> = emptyMap(),
    val history: HistorySnapshot = HistorySnapshot(),
    val lastSessionId: String = "",
) {
    fun tally(limit: Double): MatchTally = wins[limit.toString()] ?: MatchTally()

    /** With a finished match added. The same session counts once. */
    fun plus(sessionId: String, state: GameState): MatchRecord {
        val match = state.match ?: return this
        val limit = state.rules.match?.limit ?: return this
        if (sessionId == lastSessionId || state.outcome == null) return this
        val t = tally(limit)
        val now = if (state.outcome == Outcome.Won) t.copy(player = t.player + 1) else t.copy(adversary = t.adversary + 1)
        return MatchRecord(wins + (limit.toString() to now), HistorySnapshot.of(match.history), sessionId)
    }
}

/** match.json, and one line per finished match in matches.csv. */
class MatchStore(private val file: File, private val log: File) {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    fun read(): MatchRecord = synchronized(lock) {
        runCatching { json.decodeFromString(MatchRecord.serializer(), file.readText()) }.getOrDefault(MatchRecord())
    }

    /** Counts a finished match; false if it could not be written. */
    fun finish(sessionId: String, state: GameState): Boolean = synchronized(lock) {
        val before = read()
        val after = before.plus(sessionId, state)
        if (after == before) return true
        return runCatching {
            val temp = File(file.parentFile, "${file.name}.tmp")
            temp.writeText(json.encodeToString(MatchRecord.serializer(), after))
            if (!temp.renameTo(file)) { file.delete(); check(temp.renameTo(file)) }
            if (!log.exists()) log.writeText("ended_ms,threshold,cap,winner,outcome,pieces,lines,penalties,fallbacks,ticks\n")
            val r = state.rules.match as MatchRules
            val m = state.match!!
            val outcome = (state.outcome as? Outcome.Lost)?.reason?.name ?: "CAP"
            log.appendText("${System.currentTimeMillis()},${r.limit},${r.cap},${if (state.outcome == Outcome.Won) "player" else "adversary"}," +
                "$outcome,${state.pieces},${state.lines},${m.penalties},${m.fallbacks},${state.ticks}\n")
        }.isSuccess
    }
}
