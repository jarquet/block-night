package pt.tiago.blocknight.core

import org.junit.Assert
import org.junit.Test
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import pt.tiago.blocknight.core.rules.MatchHistory
import pt.tiago.blocknight.core.rules.MatchRule
import pt.tiago.blocknight.core.rules.MatchRules

/** Player vs Adversary: the rule against the simulator's vectors, and the queue it deals into. */
class MatchTest {
    private fun rules(cap: Int = 1000, limit: Double = 0.01, start: MatchHistory = MatchHistory(), mode: Mode = Mode.ADVERSARY) = Rules(
        mode = mode, speedLevel = 1, previewCount = 1, allowHold = true, seed = 42, garbageSeed = 1, opening = emptyList(),
        initialBoard = Board.empty(), objective = null, maxPieces = null, risingGarbage = null,
        match = if (mode == Mode.ADVERSARY) MatchRules(cap, limit, start) else null)

    private fun GameState.tick(vararg c: Command) = Engine.step(this, c.toList()).state
    private fun GameState.lock() = tick(Command.HARD_DROP)
    private fun GameState.dealt(t: PieceType) = assertNotNull(Engine.deal(this, assertNotNull(Engine.openPick(this)), t))
    private fun GameState.untilSpawn(): GameState { var s = this; repeat(200) { if (s.active == null && !s.isFinished) s = s.tick() }; return s }

    @Test
    fun ruleMatchesTheSimulator() {
        val text = MatchTest::class.java.getResource("/match_rule.json")!!.readText()
        var picks = 0
        var penalties = 0
        for (case in Json.parseToJsonElement(text).jsonObject.getValue("cases").jsonArray.map { it.jsonObject }) {
            val limit = case.getValue("limit").jsonPrimitive.double
            val left = case.getValue("left").jsonPrimitive.content
            val would = case.getValue("would").jsonArray
            var h = MatchHistory()
            case.getValue("picks").jsonPrimitive.content.forEachIndexed { i, c ->
                val mask = MatchRule.wouldTrigger(h, limit).foldIndexed(0) { s, acc, w -> if (w) acc or (1 shl s) else acc }
                assertEquals(would[i].jsonPrimitive.int, mask, "${case["style"]} at $limit, pick $i")
                val before = h.penaltyLeft
                h = MatchRule.record(h, c - '0', limit)
                assertEquals(left[i] - '0', h.penaltyLeft, "${case["style"]} at $limit, penalty after pick $i")
                if (before == 0 && h.penaltyLeft > 0) penalties++
                picks++
            }
        }
        println("match rule: $picks picks, $penalties penalties")
        assertTrue(picks > 10_000 && penalties > 100)
    }

    @Test
    fun aPickIsOpenOnlyBetweenTheLockAndTheDeal() {
        val s = Engine.newGame(rules())
        assertEquals(BagRandomizer.pieceAt(s.rules, 0), s.active!!.type)
        assertEquals(BagRandomizer.pieceAt(s.rules, 1), Engine.previewAt(s, 0))
        assertNull(Engine.openPick(s))
        val locked = s.lock()
        assertEquals(2, Engine.openPick(locked))
        assertNull(Engine.deal(locked, 1, PieceType.S), "a position already filled")
        assertNull(Engine.deal(locked, 3, PieceType.S), "a position not open yet")
        assertNull(Engine.deal(locked, 2, PieceType.MONO), "not one of the seven")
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
    fun theFirstHoldTakesNextAndTheBagFillsIt() {
        val s = Engine.newGame(rules())
        val held = s.tick(Command.HOLD)
        assertEquals(s.active!!.type, held.hold)
        assertEquals(BagRandomizer.pieceAt(s.rules, 1), held.active!!.type)
        assertEquals(BagRandomizer.pieceAt(s.rules, 2), Engine.previewAt(held, 0))
        assertEquals(emptyList<Int>(), held.match!!.history.picks)
        val locked = held.lock()
        assertEquals(3, Engine.openPick(locked))
        // A later hold swaps, and leaves the queue alone.
        val later = locked.dealt(PieceType.T).untilSpawn().tick(Command.HOLD)
        assertEquals(PieceType.T, Engine.previewAt(later, 0))
    }

    @Test
    fun penaltyPicksAreNotCountedAndDoNotStack() {
        // 4 S in a row are allowed at 1%, a fifth is not (sim: a run of 5 is less than 1% likely in 280).
        val fair = MatchHistory(List(280) { (it * 3) % 7 }, List(7) { it }, 1)
        val limit = 0.01
        var h = fair
        repeat(20) { if (h.penaltyLeft == 0) h = MatchRule.record(h, 3, limit) }
        assertEquals(MatchRule.PENALTY_PICKS, h.penaltyLeft)
        val counted = h.picks
        repeat(MatchRule.PENALTY_PICKS) {
            assertFalse(MatchRule.wouldTrigger(h, limit).any { it })
            h = MatchRule.record(h, 3, limit)
            assertEquals(counted, h.picks)
        }
        assertEquals(0, h.penaltyLeft)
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
    fun aMatchSurvivesSavingMidPenaltyAndWithAnOpenPick() {
        val start = MatchHistory(List(280) { (it * 3) % 7 }, List(7) { it }, 1, penaltyLeft = 2)
        val r = rules(start = start)
        val open = Engine.newGame(r).lock()
        val inPenalty = open.dealt(PieceType.I)
        assertEquals(1, inPenalty.match!!.history.penaltyLeft)
        for (s in listOf(open, inPenalty, inPenalty.untilSpawn())) {
            val json = Json.encodeToString(GameSnapshot.serializer(), GameSnapshot.of(s))
            // The rules of a resumed match need not know the history it started with.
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
        assertNull(Engine.deal(s.lock(), 2, PieceType.S))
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
