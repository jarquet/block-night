package pt.tiago.blocknight.core

import org.junit.Assert
import org.junit.Test
import kotlinx.serialization.json.Json
import pt.tiago.blocknight.core.model.Board
import pt.tiago.blocknight.core.model.Command
import pt.tiago.blocknight.core.model.GameSnapshot
import pt.tiago.blocknight.core.model.GameState
import pt.tiago.blocknight.core.model.LossReason
import pt.tiago.blocknight.core.model.Mode
import pt.tiago.blocknight.core.model.Outcome
import pt.tiago.blocknight.core.model.PieceType
import pt.tiago.blocknight.core.model.Rules
import pt.tiago.blocknight.core.model.StateHash
import pt.tiago.blocknight.core.random.BagRandomizer
import pt.tiago.blocknight.core.rules.Engine
import pt.tiago.blocknight.core.rules.MatchRule
import pt.tiago.blocknight.core.rules.MatchRules

/** Player vs Adversary: the draw from the odds, and the queue it deals into. */
class MatchTest {
    private fun rules(cap: Int = 1000, dial: Double = 0.03, mode: Mode = Mode.ADVERSARY) = Rules(
        mode = mode, speedLevel = 1, previewCount = 1, allowHold = mode != Mode.ADVERSARY, seed = 42, garbageSeed = 1, opening = emptyList(),
        initialBoard = Board.empty(), objective = null, maxPieces = null, risingGarbage = null,
        match = if (mode == Mode.ADVERSARY) MatchRules(cap, dial) else null)

    private fun GameState.tick(vararg c: Command) = Engine.step(this, c.toList()).state
    private fun GameState.lock() = tick(Command.HARD_DROP)
    private fun GameState.dealt(t: PieceType) = assertNotNull(Engine.deal(this, assertNotNull(Engine.openPick(this)), sure(t)))
    private fun GameState.untilSpawn(): GameState { var s = this; repeat(200) { if (s.active == null && !s.isFinished) s = s.tick() }; return s }

    private fun sure(t: PieceType) = List(7) { if (it == t.ordinal) 1.0 else 0.0 }

    @Test
    fun drawsFollowTheOdds() {
        val odds = listOf(0.05, 0.1, 0.1, 0.3, 0.25, 0.2, 0.0)
        val n = 100_000
        val counts = IntArray(7)
        for (i in 0 until n) counts[MatchRule.draw(42, i, odds)]++
        for (s in 0 until 7) assertTrue(kotlin.math.abs(counts[s] / n.toDouble() - odds[s]) < 0.006, "shape $s: ${counts[s]}")
        assertEquals(0, counts[6])
        // Neighbouring positions are independent: the same shape twice as often as the odds say.
        val same = (1 until n).count { MatchRule.draw(42, it, odds) == MatchRule.draw(42, it - 1, odds) } / n.toDouble()
        assertTrue(kotlin.math.abs(same - odds.sumOf { it * it }) < 0.006, "$same")
        assertEquals((0 until 50).map { MatchRule.draw(7, it, odds) }, (0 until 50).map { MatchRule.draw(7, it, odds) })
        assertNotEquals((0 until 50).map { MatchRule.draw(7, it, odds) }, (0 until 50).map { MatchRule.draw(8, it, odds) })
    }

    @Test
    fun badOddsAreRefusedAndEvidenceAddsUp() {
        val open = Engine.newGame(rules()).lock()
        for (bad in listOf(List(6) { 1 / 6.0 }, List(7) { 1.0 }, List(7) { Double.NaN }, listOf(-0.5, 1.5, 0.0, 0.0, 0.0, 0.0, 0.0)))
            assertNull(Engine.deal(open, 2, bad))
        assertTrue(kotlin.math.abs(assertNotNull(Engine.deal(open, 2, List(7) { 1 / 7.0 })).match!!.evidence) < 1e-9)
        val one = open.dealt(PieceType.S).untilSpawn().lock().dealt(PieceType.S)
        assertTrue(kotlin.math.abs(one.match!!.evidence - 2 * kotlin.math.log10(7.0)) < 1e-9)
        assertEquals(2, one.match!!.history.run)
    }

    @Test
    fun thePauseIsShortOnlyInAMatch() {
        fun pause(s: GameState): Int { var x = s; var t = 0; while (x.active == null) { x = x.tick(); t++ }; return t }
        assertEquals(Engine.MATCH_ARE_TICKS, pause(Engine.newGame(rules()).lock().dealt(PieceType.T)))
        assertEquals(Engine.ARE_TICKS, pause(Engine.newGame(rules(mode = Mode.ZEN)).lock()))
        // A line clear adds no pause in a match, and still does elsewhere.
        val almost = Board.empty().edit { c -> for (x in 0 until 10) if (x !in 3..6) c[x] = 1 }
        fun clear(mode: Mode): GameState {
            var g = Engine.newGame(rules(mode = mode).copy(initialBoard = almost))
            g = g.copy(active = g.active!!.copy(type = PieceType.I, rot = 0, x = 3, y = 10)).lock()
            assertEquals(1, g.lines)
            return if (mode == Mode.ADVERSARY) g.dealt(PieceType.T) else g
        }
        assertEquals(Engine.MATCH_ARE_TICKS, pause(clear(Mode.ADVERSARY)))
        assertEquals(Engine.ARE_TICKS + Engine.LINE_CLEAR_DELAY_TICKS, pause(clear(Mode.ZEN)))
    }

    @Test
    fun aMatchHasNoHold() {
        val s = Engine.newGame(rules()).tick(Command.HOLD)
        assertNull(s.hold)
        assertEquals(BagRandomizer.pieceAt(s.rules, 0), s.active!!.type)
    }

    @Test
    fun aPickIsOpenOnlyBetweenTheLockAndTheDeal() {
        val s = Engine.newGame(rules())
        assertEquals(BagRandomizer.pieceAt(s.rules, 0), s.active!!.type)
        assertEquals(BagRandomizer.pieceAt(s.rules, 1), Engine.previewAt(s, 0))
        assertNull(Engine.openPick(s))
        val locked = s.lock()
        assertEquals(2, Engine.openPick(locked))
        assertNull(Engine.deal(locked, 1, sure(PieceType.S)), "a position already filled")
        assertNull(Engine.deal(locked, 3, sure(PieceType.S)), "a position not open yet")
        val dealt = locked.dealt(PieceType.S)
        assertNull(Engine.openPick(dealt))
        assertEquals(listOf(PieceType.S.ordinal), dealt.match!!.history.picks)
        val next = dealt.untilSpawn()
        assertEquals(BagRandomizer.pieceAt(s.rules, 1), next.active!!.type)
        assertEquals(PieceType.S, Engine.previewAt(next, 0))
        assertEquals(PieceType.S, next.lock().dealt(PieceType.I).untilSpawn().active!!.type)
    }

    @Test
    fun withoutAPickTheBagDealsAndDoesNotCount() {
        var s = Engine.newGame(rules()).lock()
        var ticks = 0
        while (s.active == null) { s = s.tick(); ticks++ }
        assertTrue(ticks in Engine.PICK_WAIT_TICKS..Engine.PICK_WAIT_TICKS + 40, "$ticks ticks")
        assertEquals(1, s.match!!.fallbacks)
        assertEquals(emptyList<Int>(), s.match!!.history.picks)
        assertEquals(BagRandomizer.pieceAt(s.rules, 2), Engine.previewAt(s, 0))
    }

    @Test
    fun thePlayerWinsAtTheCapAndLosesOnATopOut() {
        var s = Engine.newGame(rules(cap = 3))
        repeat(2) { s = s.lock().dealt(PieceType.O).untilSpawn() }
        s = s.lock()
        assertEquals(Outcome.Won, s.outcome)
        assertEquals(3, s.pieces)
        s = Engine.newGame(rules())
        var guard = 0
        while (!s.isFinished && guard++ < 60) { s = s.lock(); if (!s.isFinished) s = s.dealt(PieceType.O).untilSpawn() }
        assertTrue(s.outcome is Outcome.Lost, "${s.outcome}")
        assertEquals(0, s.zenClears)
        assertNotEquals(Outcome.Lost(LossReason.OUT_OF_PIECES), s.outcome)
    }

    @Test
    fun aMatchSurvivesSavingWithAnOpenPick() {
        val open = Engine.newGame(rules()).lock().dealt(PieceType.I).untilSpawn().lock()
        for (s in listOf(open, open.dealt(PieceType.I), open.dealt(PieceType.Z).untilSpawn())) {
            val json = Json.encodeToString(GameSnapshot.serializer(), GameSnapshot.of(s))
            val back = Json.decodeFromString(GameSnapshot.serializer(), json).restore(rules())
            assertEquals(s.copy(rules = back.rules), back)
            assertEquals(StateHash.of(s), StateHash.of(back))
            assertEquals(Engine.openPick(s), Engine.openPick(back))
        }
    }

    @Test
    fun otherModesHaveNoMatchAndLoadOldSaves() {
        val s = Engine.newGame(rules(mode = Mode.ZEN))
        assertNull(s.match)
        assertNull(Engine.openPick(s.lock()))
        assertNull(Engine.deal(s.lock(), 2, sure(PieceType.S)))
        for (i in 0 until 3) assertEquals(BagRandomizer.pieceAt(s.rules, 1 + i), Engine.previewAt(s, i))
        val json = Json.encodeToString(GameSnapshot.serializer(), GameSnapshot.of(s))
        assertFalse("match" in json)
        assertEquals(s, Json.decodeFromString(GameSnapshot.serializer(), json).restore(s.rules))
    }
}

private fun assertEquals(expected: Any?, actual: Any?, message: String = "") = Assert.assertEquals(message, expected, actual)
private fun assertNotEquals(unexpected: Any?, actual: Any?) = Assert.assertNotEquals(unexpected, actual)
private fun assertTrue(actual: Boolean, message: String = "") = Assert.assertTrue(message, actual)
private fun assertFalse(actual: Boolean) = Assert.assertFalse(actual)
private fun assertNull(actual: Any?, message: String = "") = Assert.assertNull(message, actual)
private fun <T : Any> assertNotNull(actual: T?): T { Assert.assertNotNull(actual); return actual!! }
