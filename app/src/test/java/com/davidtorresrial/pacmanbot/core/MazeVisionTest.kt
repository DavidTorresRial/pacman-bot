package com.davidtorresrial.pacmanbot.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vision against real captures from the phone (src/test/resources/frames). */
class MazeVisionTest {

    private fun settled(name: String) = Frames.settle(MazeVision(), Frames.load(name))

    private fun wallMask(f: MazeFrame) = BooleanArray(f.cell.size) { f.cell[it] == Cell.WALL }

    @Test
    fun `reads a full maze with player, ghost, food and power-ups`() {
        val f = settled("shot_4.png")
        assertFalse(f.menu)
        assertTrue("map should settle", f.mapReady)
        assertTrue(f.ready)
        assertEquals(7, f.playerCol); assertEquals(9, f.playerRow)
        assertTrue(f.playerReal)
        assertEquals(2, f.ghostCol); assertEquals(7, f.ghostRow)
        assertFalse(f.ghostEdible)
        assertTrue("food count ${f.foodCount}", f.foodCount in 120..140)
        assertEquals(4, f.cell.count { it == Cell.POWER })
    }

    @Test
    fun `outer ring is always wall`() {
        val f = settled("shot_4.png")
        for (c in 0 until f.cols) {
            assertEquals(Cell.WALL, f.cell[f.index(c, 0)])
            assertEquals(Cell.WALL, f.cell[f.index(c, f.rows - 1)])
        }
        for (r in 0 until f.rows) {
            assertEquals(Cell.WALL, f.cell[f.index(0, r)])
            assertEquals(Cell.WALL, f.cell[f.index(f.cols - 1, r)])
        }
    }

    @Test
    fun `same level gives the same walls in different moments of the game`() {
        // Two captures of the same round, seconds apart, with different food eaten and
        // sprites in different places: the wall layout must not change.
        assertArrayEquals(wallMask(settled("shot_4.png")), wallMask(settled("shot_6.png")))
    }

    @Test
    fun `brick results screen is a menu, never a playable maze`() {
        // The game-over screen is the brick background with a results card: almost no
        // black. A synthetic brick pattern stands in for it.
        val w = 360; val h = 732
        val bricks = IntArray(w * h) { i ->
            val x = i % w; val y = i / w
            if (y % 24 == 0 || (x + (y / 24) * 20) % 40 == 0) 0xFF5A1F3C.toInt() else 0xFF8E3A63.toInt()
        }
        val v = MazeVision()
        var f: MazeFrame? = null
        repeat(30) { f = v.analyze(bricks, w, h, 2f) }
        assertTrue(f!!.menu)
        assertFalse(f!!.mapReady)
        assertFalse(f!!.ready)
    }

    @Test
    fun `dimmed round intro is not learned as a map`() {
        // During the "Round 1" banner the maze is drawn dimmed and without food.
        val f = settled("shot_3.png")
        assertFalse(f.menu)
        assertFalse(f.mapReady)
        assertFalse(f.ready)
        assertEquals(0, f.foodCount)
    }

    @Test
    fun `vulnerable ghost is recognised by its eyes`() {
        val f = settled("shot_13.png")
        assertTrue(f.ghostEdible)
        assertEquals(11, f.ghostCol); assertEquals(14, f.ghostRow)
    }

    @Test
    fun `map is not ready after a single frame`() {
        val img = Frames.load("shot_4.png")
        val f = MazeVision().analyze(img.pixels, img.w, img.h, 2f)
        assertFalse("needs several stable frames", f.mapReady)
    }

    @Test
    fun `positions are reported in real screen pixels`() {
        val f = settled("shot_4.png")
        // Capture is half resolution, so screen px = 2 x capture px, inside the player's cell.
        val left = (f.originX + f.playerCol * f.cellW) * 2
        val top = (f.originY + f.playerRow * f.cellH) * 2
        assertTrue(f.playerX.toFloat() in left..left + f.cellW * 2)
        assertTrue(f.playerY.toFloat() in top..top + f.cellH * 2)
    }

    @Test
    fun `colour classifiers use ratios so dimmed sprites still match`() {
        val v = MazeVision()
        assertTrue(v.isPlayer(158, 149, 124))   // measured bun colour
        assertTrue(v.isPlayer(213, 194, 152))
        assertTrue(v.isPlayer(37, 27, 16))      // same sprite while fading in
        assertFalse(v.isPlayer(243, 174, 0))    // gold decoration
        assertFalse(v.isPlayer(200, 200, 200))  // grey / ghost eyes
        assertFalse(v.isPlayer(120, 30, 50))    // maroon background
        assertTrue(v.isGhostBlue(60, 110, 200))
        assertTrue(v.isGhostBlue(20, 25, 45))   // dimmed ghost
        assertFalse(v.isGhostBlue(200, 200, 200))
    }

    @Test
    fun `a black screen is not mistaken for a maze full of corridors`() {
        val w = 360; val h = 732
        val black = IntArray(w * h) { 0xFF000000.toInt() }
        val v = MazeVision()
        var f: MazeFrame? = null
        repeat(30) { f = v.analyze(black, w, h, 2f) }
        assertFalse(f!!.ready)
        assertFalse(f!!.mapReady)
        assertEquals(-1, f!!.playerCol)
    }
}
