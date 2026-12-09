package com.davidtorresrial.pacmanbot.core

/** A direction on the virtual D-pad. [NONE] means "release / do nothing". */
enum class Move { UP, DOWN, LEFT, RIGHT, NONE }

/** A pixel position (used for the debug trail). */
data class Point(val x: Int, val y: Int)

/** Cell classes of the maze grid. The numeric values are also the wire/JSON format. */
object Cell {
    const val OPEN = 0
    const val WALL = 1
    const val FOOD = 2
    /** Power-up: walkable, and eating it makes the ghost vulnerable. */
    const val POWER = 3
}

/**
 * Fixed geometry of the board, measured on a 360x732 capture (half resolution).
 *
 * The food dots sit at x = 66, 85, 104... and y = 214, 233, 252..., so the grid has an
 * exact 19 px pitch with its origin at (37.5, 185.5): 15 columns x 19 rows.
 * Other capture sizes are handled by scaling these values.
 */
object Board {
    const val COLS = 15
    const val ROWS = 19
    const val ORIGIN_X = 37.5f
    const val ORIGIN_Y = 185.5f
    const val CELL_PX = 19f
    const val REF_W = 360f
    const val REF_H = 732f
}

/**
 * Everything the vision layer extracts from one frame. The AI only ever sees this,
 * never pixels, which is what makes both halves testable on their own.
 *
 * Positions come in two flavours: grid cells (col/row) and real screen pixels (x/y,
 * already multiplied by [invScale] so they can be used directly for gestures).
 */
data class MazeFrame(
    val cols: Int,
    val rows: Int,
    val cell: IntArray,
    val playerCol: Int,
    val playerRow: Int,
    val playerX: Int,
    val playerY: Int,
    val ghostCol: Int,
    val ghostRow: Int,
    val ghostX: Int,
    val ghostY: Int,
    /** The ghost is in its vulnerable "white eyes" state and can be eaten. */
    val ghostEdible: Boolean,
    val foodCount: Int,
    val ready: Boolean,
    // Grid geometry in CAPTURE pixels, used to draw debug overlays on the screenshot.
    val originX: Float = 0f,
    val originY: Float = 0f,
    val cellW: Float = 1f,
    val cellH: Float = 1f,
    /** Capture -> real screen scale factor. */
    val invScale: Float = 1f,
    /** The maze has been fully read and has been stable for a while: safe to play. */
    val mapReady: Boolean = false,
    /** Menu / game-over screen: there is no maze on screen. */
    val menu: Boolean = false,
    /**
     * True when the player position comes from a real detection in THIS frame, false when
     * it is the short "hold" of the last known position. Anything that learns permanent
     * facts about the map must only trust real detections.
     */
    val playerReal: Boolean = false
) {
    fun index(col: Int, row: Int) = row * cols + col
    val playerCell: Int get() = if (playerCol < 0) -1 else index(playerCol, playerRow)
    val ghostCell: Int get() = if (ghostCol < 0) -1 else index(ghostCol, ghostRow)
}
