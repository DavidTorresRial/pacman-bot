package com.davidtorresrial.pacmanbot.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** AI decisions on small hand-made mazes, so every expectation can be checked by eye. */
class PacmanAITest {

    /**
     * `#` wall, `.` food, `o` power-up, ` ` empty corridor,
     * `P` player, `G` ghost, `E` edible ghost (all three on corridor cells).
     */
    private fun frame(vararg rows: String, mapReady: Boolean = true): MazeFrame {
        val cols = rows[0].length
        val cell = IntArray(cols * rows.size)
        var p = -1; var g = -1; var edible = false
        rows.forEachIndexed { r, line ->
            line.forEachIndexed { c, ch ->
                val i = r * cols + c
                cell[i] = when (ch) { '#' -> Cell.WALL; '.' -> Cell.FOOD; 'o' -> Cell.POWER; else -> Cell.OPEN }
                when (ch) { 'P' -> p = i; 'G' -> g = i; 'E' -> { g = i; edible = true } }
            }
        }
        val size = 10f
        return MazeFrame(
            cols = cols, rows = rows.size, cell = cell,
            playerCol = p % cols, playerRow = p / cols,
            playerX = ((p % cols + 0.5f) * size).toInt(), playerY = ((p / cols + 0.5f) * size).toInt(),
            ghostCol = if (g < 0) -1 else g % cols, ghostRow = if (g < 0) -1 else g / cols,
            ghostX = -1, ghostY = -1, ghostEdible = edible,
            foodCount = cell.count { it == Cell.FOOD }, ready = true,
            cellW = size, cellH = size, mapReady = mapReady, playerReal = true
        )
    }

    /** The AI waits 3 frames after the map is ready; returns the first real decision. */
    private fun decide(ai: PacmanAI, f: MazeFrame): Move {
        repeat(3) { assertEquals(Move.NONE, ai.solve(f)) }
        return ai.solve(f)
    }

    private fun step(f: MazeFrame, m: Move): Int {
        val c = f.playerCol + when (m) { Move.LEFT -> -1; Move.RIGHT -> 1; else -> 0 }
        val r = f.playerRow + when (m) { Move.UP -> -1; Move.DOWN -> 1; else -> 0 }
        return f.index(c, r)
    }

    @Test
    fun `does not move while the map is still being read`() {
        val ai = PacmanAI()
        val f = frame(
            "#######",
            "#P....#",
            "#######",
            mapReady = false
        )
        repeat(5) { assertEquals(Move.NONE, ai.solve(f)) }
        assertEquals("MAPPING", ai.dbgMode)
    }

    @Test
    fun `sweeps along the corridor towards uneaten food`() {
        val ai = PacmanAI()
        val f = frame(
            "#######",
            "#P....#",
            "#######"
        )
        assertEquals(Move.RIGHT, decide(ai, f))
        assertEquals(PacmanAI.MODE_SWEEP, ai.dbgMode)
    }

    @Test
    fun `never steps into a wall`() {
        val ai = PacmanAI()
        val f = frame(
            "#######",
            "#.#.#.#",
            "#.....#",
            "##.#P##",
            "#######"
        )
        val m = decide(ai, f)
        assertNotEquals(Move.NONE, m)
        assertNotEquals(Cell.WALL, f.cell[step(f, m)])
    }

    @Test
    fun `prefers food far from the ghost when choices are equally close`() {
        // Food above and below the player are both 1 step away; the ghost is near the top.
        val ai = PacmanAI()
        val f = frame(
            "###########",
            "#....G....#",
            "#P#######.#",
            "#.........#",
            "###########"
        )
        assertEquals(Move.DOWN, decide(ai, f))
    }

    @Test
    fun `runs away from a close ghost when no power-up is reachable first`() {
        val ai = PacmanAI()
        val f = frame(
            "#########",
            "#G.P....#",
            "#.#####.#",
            "#.......#",
            "#########"
        )
        assertEquals(Move.RIGHT, decide(ai, f))
        assertEquals(PacmanAI.MODE_ESCAPE, ai.dbgMode)
    }

    @Test
    fun `takes a power-up it can reach before the ghost`() {
        val ai = PacmanAI()
        val f = frame(
            "#########",
            "#..P.o..#",
            "#G#####.#",
            "#.......#",
            "#########"
        )
        assertEquals(Move.RIGHT, decide(ai, f))
        assertEquals(PacmanAI.MODE_SEEK_POWER, ai.dbgMode)
        assertEquals(f.index(5, 1), ai.dbgTarget)
    }

    @Test
    fun `hunts the ghost while it is edible`() {
        val ai = PacmanAI()
        val f = frame(
            "#########",
            "#..P....#",
            "#.#####.#",
            "#.....E.#",
            "#########"
        )
        decide(ai, f)
        assertEquals(PacmanAI.MODE_HUNT, ai.dbgMode)
        assertEquals(f.ghostCell, ai.dbgTarget)
    }

    @Test
    fun `reports the planned route and the remaining cells`() {
        val ai = PacmanAI()
        val f = frame(
            "#######",
            "#P....#",
            "#######"
        )
        decide(ai, f)
        // The route starts at the player and every step is to an adjacent open cell.
        val path = ai.path
        assertEquals(f.playerCell, path.first())
        for (i in 1 until path.size) {
            val a = path[i - 1]; val b = path[i]
            assertEquals(1, Math.abs(a % f.cols - b % f.cols) + Math.abs(a / f.cols - b / f.cols))
            assertNotEquals(Cell.WALL, f.cell[b])
        }
        assertEquals("R".repeat(path.size - 1), ai.dbgPath)
        assertEquals(4, ai.remainingCells(f))
    }
}
