package pt.tiago.blocknight.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import pt.tiago.blocknight.core.model.ActivePiece
import pt.tiago.blocknight.core.model.Board
import pt.tiago.blocknight.core.model.Command
import pt.tiago.blocknight.core.model.Mode
import pt.tiago.blocknight.core.model.PieceType
import pt.tiago.blocknight.core.model.Srs
import pt.tiago.blocknight.core.random.BagRandomizer
import pt.tiago.blocknight.core.rules.Engine

/** Marquee Board (versão API): tabuleiro 20 × 40, sacos de 12 peças, um topo atingido remove 7 linhas. */
class MarqueeTest {
    private fun marquee(seed: Long = 3L) = rules(mode = Mode.MARQUEE, seed = seed, board = Board.empty(20, 40))

    @Test
    fun `bags hold all twelve pieces`() {
        val r = marquee()
        for (bag in 0 until 50) {
            val pieces = (0 until 12).map { BagRandomizer.pieceAt(r, bag * 12 + it) }
            assertEquals(PieceType.entries.toSet(), pieces.toSet())
        }
    }

    @Test
    fun `pieces spawn centred above the 40 visible rows`() {
        val s = Engine.newGame(marquee())
        val p = s.active!!
        assertEquals(20, s.board.width)
        assertEquals(Srs.spawnX(p.type) + 5, p.x)
        assertTrue(p.y >= 38)
    }

    @Test
    fun `small pieces have the right cells in every rotation`() {
        for (t in listOf(PieceType.MONO, PieceType.DOMINO, PieceType.TRI_I, PieceType.TRI_V, PieceType.SPLIT)) {
            val n = mapOf(PieceType.MONO to 1, PieceType.DOMINO to 2, PieceType.TRI_I to 3, PieceType.TRI_V to 3,
                PieceType.SPLIT to 2).getValue(t)
            for (rot in 0..3) assertEquals(2 * n, Srs.cells(t, rot).size)
        }
        // The split: two cells two apart, on a row or a column.
        val c = Srs.cells(PieceType.SPLIT, 1)
        assertEquals(2, kotlin.math.abs(c[0] - c[2]) + kotlin.math.abs(c[1] - c[3]))
    }

    @Test
    fun `a held piece comes back at the top of the big board`() {
        var s = Engine.newGame(marquee())
        s = Engine.step(s, listOf(Command.HOLD)).state            // the first piece goes to the hold box
        s = Engine.step(s, listOf(Command.HARD_DROP)).state
        repeat(10) { s = Engine.step(s, emptyList()).state }
        val held = s.hold!!
        s = Engine.step(s, listOf(Command.HOLD)).state            // and comes back
        val p = s.active!!
        assertEquals(held, p.type)
        assertEquals(Srs.spawnX(held) + 5, p.x)
        assertTrue("spawned at row ${p.y}", p.y >= 38)
    }

    @Test
    fun `hard drops stack up and a top-out removes seven rows, never ending the game`() {
        var s = Engine.newGame(marquee())
        var clears = 0
        repeat(2000) {
            val before = s.zenClears
            s = Engine.step(s, listOf(Command.HARD_DROP)).state
            repeat(10) { s = Engine.step(s, emptyList()).state }
            if (s.zenClears > before) clears++
        }
        assertEquals(null, s.outcome)
        assertTrue("expected Zen-style clears, got $clears", clears > 5)
        assertEquals(0, s.lines)  // column 19 is never reached by centred drops, so no row is ever full
    }
}
