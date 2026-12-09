package com.davidtorresrial.pacmanbot.core

import kotlin.math.abs

/**
 * Turns raw ARGB pixels into a [MazeFrame]: the maze grid, the food, the power-ups, the
 * player and the ghost.
 *
 * It is pure Kotlin (no Android types), so the exact same code runs on the phone and in
 * JVM unit tests against real screenshots.
 *
 * The hard part is not reading one frame but staying stable across thousands of them:
 * sprites fade in and out, the intro draws a dimmed half-maze, the player sits on cell
 * borders, sprites bleed into neighbouring wall cells. Most of the state below exists to
 * make the map and the positions *stable over time* instead of flickering per frame.
 */
class MazeVision {

    // --- Diagnostics (read by the capture service for logs and the live viewer) ---
    /** Player-coloured samples on the whole board. */
    var playerSamples = 0
        private set
    /** Player-coloured samples in the winning cell. */
    var playerBestCell = 0
        private set
    /** Consecutive frames without a real player detection. */
    var lostFrames = 0
        private set

    // Temporal wall vote per cell (+wall / -corridor), with Schmitt hysteresis in
    // wallState. The maze never changes within a level, so a cell should only flip with
    // consistent evidence, not because of one noisy frame.
    private var wallVote: IntArray? = null
    private var wallState: BooleanArray? = null
    // "Proven corridor" latch: food or a sprite has been seen here, so it is walkable.
    private var everOpen: BooleanArray? = null
    private var openVote: IntArray? = null
    // Remembered food: once seen it stays until the player walks over it. The ghost
    // covering a dot does not mean the dot is gone.
    private var foodState: BooleanArray? = null
    // Map settling: when the wall/corridor classification stops changing for a number of
    // frames (and the food count stops growing) the maze is considered fully read.
    private var mapSnapshot: BooleanArray? = null
    private var mapStable = 0
    private var readyFoodPrev = -1
    private var readyFoodStable = 0
    var mapReady = false
        private set
    /** False on menus and the game-over screen. */
    var mazePresent = false
        private set
    private var wasMenu = false
    private var prevFood = -1

    private var lastPCol = -1
    private var lastPRow = -1
    private var lastPx = -1
    private var lastPy = -1
    private var jumpReject = 0
    private var lastTrailCol = -1   // previous player cell: its trail is corridor too
    private var lastTrailRow = -1

    // Last known ghost position (smooths short drop-outs to -1,-1).
    private var lastGCol = -1
    private var lastGRow = -1
    private var lastGx = -1
    private var lastGy = -1
    private var lastEdible = false
    private var edibleConf = 0       // "edible" confidence, with temporal hysteresis
    private var ghostMissing = 0     // consecutive frames with no ghost signal

    /**
     * Player sprite: toasted bun colour. Measured on real captures (8 samples):
     * R 158-213, G 149-194, B 124-152, i.e. r/g 1.00-1.29, g/b 1.14-1.55, b/r 0.60-0.83.
     *
     * Everything is expressed as RATIOS, not brightness, so the dimmed sprite while it
     * respawns (~37,27,16) still matches. Gold maze decoration is rejected by b/r < 0.40,
     * the maroon background by g/r < 0.60, greys and whites by b/r > 0.85 and g/b < 1.08.
     */
    internal fun isPlayer(r: Int, g: Int, b: Int): Boolean =
        r > 30 &&
            r * 100 >= g * 95 &&   // r >= ~0.95 g
            g * 5 > r * 3 &&       // g/r > 0.60
            g * 100 >= b * 95 &&   // g >= ~0.95 b
            g * 25 > b * 27 &&     // g/b > 1.08
            b * 5 > r * 2 &&       // b/r > 0.40
            b * 20 < r * 17        // b/r < 0.85

    internal fun isGold(r: Int, g: Int, b: Int): Boolean =
        r > 140 && g * 2 > r && b * 5 < r * 2

    /** The ghost also fades while respawning, so blue is defined by ratio as well. */
    internal fun isGhostBlue(r: Int, g: Int, b: Int): Boolean =
        b > 30 && b * 10 > r * 13 && b * 10 > g * 12

    /**
     * Cell assignment with hysteresis: keep the previous cell unless the centroid moves
     * more than 0.25 cells into the new one. This kills cell flicker when the player sits
     * exactly on a border. The result is also clamped to the interior (1..count-2): the
     * outer ring is always wall, so a centroid there is noise.
     */
    private fun stickyCell(frac: Float, last: Int, count: Int): Int {
        if (last < 0) return frac.toInt().coerceIn(1, count - 2)
        val res = if (frac >= last - 0.25f && frac < last + 1.25f) last else frac.toInt()
        return res.coerceIn(1, count - 2)
    }

    /**
     * Analyses one frame.
     *
     * @param pixels ARGB pixels, row-major, `w * h` long.
     * @param invScale factor from capture pixels to real screen pixels.
     */
    fun analyze(pixels: IntArray, w: Int, h: Int, invScale: Float): MazeFrame {
        require(pixels.size >= w * h) { "pixel buffer too small" }

        // Grid scaled in case the capture is not exactly 360x732.
        val scx = w / Board.REF_W
        val scy = h / Board.REF_H
        val cellW = Board.CELL_PX * scx
        val cellH = Board.CELL_PX * scy
        val startX = Board.ORIGIN_X * scx
        val startY = Board.ORIGIN_Y * scy
        val cols = Board.COLS
        val rows = Board.ROWS
        val n = cols * rows

        // Per-cell colour histograms.
        val red = IntArray(n)
        val struct = IntArray(n)
        val dark = IntArray(n)
        val gold = IntArray(n)
        val player = IntArray(n)
        val white = IntArray(n)   // ghost eyes
        val black = IntArray(n)   // pure black = corridor evidence
        val blue = IntArray(n)    // ghost body = corridor evidence too

        val playerXs = ArrayList<Int>()
        val playerYs = ArrayList<Int>()
        val ghostXs = ArrayList<Int>()
        val ghostYs = ArrayList<Int>()
        val whiteXs = ArrayList<Int>()
        val whiteYs = ArrayList<Int>()

        val x0 = startX.toInt().coerceAtLeast(0)
        val x1 = (startX + cols * cellW).toInt().coerceAtMost(w)
        val y0 = startY.toInt().coerceAtLeast(0)
        val y1 = (startY + rows * cellH).toInt().coerceAtMost(h)
        val step = 2   // sample every other pixel: 4x cheaper, still ~80 samples per cell

        // Game vs menu: the real maze is ~44% black corridors; the results screen is
        // purple brick (~1% black).
        var blackCount = 0
        var sampleCount = 0

        var y = y0
        while (y < y1) {
            val row = y * w
            val cr = ((y - startY) / cellH).toInt()
            var x = x0
            while (x < x1) {
                val cc = ((x - startX) / cellW).toInt()
                if (cc in 0 until cols && cr in 0 until rows) {
                    val ci = cr * cols + cc
                    val p = pixels[row + x]
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    sampleCount++
                    // Order matters: the player must be tested BEFORE "black", because the
                    // dimmed sprite is dark (37,27,16) and would otherwise read as corridor.
                    when {
                        isGhostBlue(r, g, b) -> { ghostXs.add(x); ghostYs.add(y); dark[ci]++; blue[ci]++ }
                        // Vulnerable ghost eyes: grey/white. Measured 212-250 on all three
                        // channels; nothing else in the maze is that grey. There are only
                        // ~14 eye pixels, so the threshold must catch all of them.
                        r > 200 && g > 200 && b > 200 -> { whiteXs.add(x); whiteYs.add(y); white[ci]++; dark[ci]++ }
                        r > 185 && r > g * 2 && r > b * 3 -> red[ci]++
                        isPlayer(r, g, b) -> { playerXs.add(x); playerYs.add(y); dark[ci]++; player[ci]++ }
                        r < 75 && g < 75 && b < 75 -> { dark[ci]++; blackCount++; black[ci]++ }
                        isGold(r, g, b) -> gold[ci]++
                        else -> struct[ci]++
                    }
                }
                x += step
            }
            y += step
        }
        mazePresent = sampleCount > 0 && blackCount * 100 >= sampleCount * 18

        if (wallVote == null || wallVote!!.size != n) wallVote = IntArray(n)
        if (wallState == null || wallState!!.size != n) wallState = BooleanArray(n)
        if (everOpen == null || everOpen!!.size != n) everOpen = BooleanArray(n)
        if (openVote == null || openVote!!.size != n) openVote = IntArray(n)
        if (foodState == null || foodState!!.size != n) foodState = BooleanArray(n)
        if (mapSnapshot == null || mapSnapshot!!.size != n) { mapSnapshot = BooleanArray(n); mapStable = 0 }
        val wallVote = wallVote!!
        val wallState = wallState!!
        val everOpen = everOpen!!
        val openVote = openVote!!
        val foodState = foodState!!

        // Do not accumulate anything until the map is complete and stable: during the
        // "Round N" intro the maze is drawn dimmed and half-finished, and latching that
        // would poison the whole round. Until mapReady, classify from this frame only.
        if (!mapReady) { everOpen.fill(false); openVote.fill(0) }

        val cell = IntArray(n)
        var foodCount = 0
        for (i in 0 until n) {
            // Food is remembered until the player eats it (cleared below).
            if (red[i] >= 2) foodState[i] = true
            val hasFood = foodState[i]

            // Robust corridor rule, independent of how walls are drawn: only corridors can
            // hold food or a sprite. Walls never do. So this evidence is latched.
            // Sprites bleed 3-5 samples into the wall cell next to them; a sprite really
            // inside a cell leaves 12-30. The high thresholds keep walls from opening up.
            if (hasFood || player[i] >= 12 || blue[i] >= 10 || white[i] >= 8) everOpen[i] = true

            // Empty corridor (no dot: tunnels, the ghost house): almost all pure black and
            // no coloured structure. Decided per frame, never latched, so a black loading
            // screen between rounds cannot open every wall forever.
            val pureCorridor = black[i] >= 30 && (gold[i] + struct[i]) <= 8

            // The wall vote is only used to reject impossible player jumps. Sprite pixels
            // do not vote: they are not the maze.
            if (player[i] < 3) {
                val structure = gold[i] + struct[i]
                val rawWall = structure > dark[i] && structure >= 4
                wallVote[i] = (wallVote[i] + if (rawWall) 1 else -2).coerceIn(-8, 12)
                if (!wallState[i] && wallVote[i] >= 6) wallState[i] = true
                else if (wallState[i] && wallVote[i] <= 1) wallState[i] = false
            }

            // Power-up: a gold glyph on lots of black. In a wall the gold FILLS the cell;
            // here black dominates. Measured: power-up gold 11-16, black 57-68, struct
            // 4-13; wall black ~0.
            val isPower = black[i] >= 20 && gold[i] >= 6 && dark[i] > gold[i] + struct[i]
            if (isPower) everOpen[i] = true

            cell[i] = when {
                hasFood -> { foodCount++; Cell.FOOD }
                isPower -> Cell.POWER
                everOpen[i] || pureCorridor -> Cell.OPEN
                else -> Cell.WALL   // default: wall
            }
        }
        // Level change (food jumps up): brand-new maze, forget everything.
        if (prevFood >= 0 && foodCount > prevFood + 30) {
            wallVote.fill(0); wallState.fill(false); everOpen.fill(false); openVote.fill(0)
            foodState.fill(false)
            mapStable = 0; mapReady = false
        }
        prevFood = foodCount

        // --- Player: the densest cell of bun-coloured samples, then the centroid of the
        // samples in its 3x3 neighbourhood. Gold-heavy cells are skipped: the blurred
        // edges of a power-up glyph leak 4-5 samples that pass the colour filter.
        var pCol = -1; var pRow = -1; var px = -1; var py = -1
        var bestCell = -1; var bestCnt = 0
        for (i in 0 until n) if (player[i] > bestCnt && gold[i] < 4) { bestCnt = player[i]; bestCell = i }
        if (bestCell >= 0 && bestCnt >= 5) {
            val dc = bestCell % cols
            val dr = bestCell / cols
            var sx = 0L; var sy = 0L; var cnt = 0
            for (k in playerXs.indices) {
                val kc = ((playerXs[k] - startX) / cellW).toInt()
                val kr = ((playerYs[k] - startY) / cellH).toInt()
                if (abs(kc - dc) <= 1 && abs(kr - dr) <= 1) { sx += playerXs[k]; sy += playerYs[k]; cnt++ }
            }
            if (cnt > 0) {
                val cx = (sx / cnt).toInt()
                val cy = (sy / cnt).toInt()
                val newCol = stickyCell((cx - startX) / cellW, lastPCol, cols)
                val newRow = stickyCell((cy - startY) / cellH, lastPRow, rows)

                // Reject impossible jumps. At 30 fps the player needs ~5 frames to cross a
                // cell, so between two frames it can only move to a neighbour. A jump that
                // keeps repeating (death / new level respawn) is accepted after 12 frames,
                // otherwise we would stay blind forever.
                val jump = if (lastPCol >= 0) abs(newCol - lastPCol) + abs(newRow - lastPRow) else 0
                // Distrust a detection inside a consolidated wall: the player cannot be
                // inside solid wall, so it is noise (unless we have no reference yet).
                val swi = newRow * cols + newCol
                val strongWall = wallState[swi] && !everOpen[swi]
                val suspect = strongWall && lastPCol >= 0 && jumpReject < 12
                if (!suspect && (lastPCol < 0 || jump <= 1 || jumpReject >= 12)) {
                    jumpReject = 0
                    px = (cx * invScale).toInt(); py = (cy * invScale).toInt()
                    pCol = newCol; pRow = newRow
                    lastPCol = pCol; lastPRow = pRow; lastPx = px; lastPy = py
                } else jumpReject++
            }
        }
        playerBestCell = bestCnt
        playerSamples = playerXs.size
        val realDetect = pCol >= 0

        // No real detection: hold the last position for a short while (~0.4 s), then
        // admit we are blind. Better to stop than to steer towards a ghost position.
        if (pCol < 0) {
            lostFrames++
            if (lostFrames <= 12 && lastPCol in 0 until cols && lastPRow in 0 until rows) {
                pCol = lastPCol; pRow = lastPRow; px = lastPx; py = lastPy
            }
        } else lostFrames = 0

        // The player's cell (and the one it came from) is corridor by definition: force it
        // open for THIS frame and reset its wall vote. It is deliberately NOT latched in
        // everOpen: if the detection were noise inside a wall, a permanent latch would
        // create an unreachable phantom cell. Food is only eaten on real detections.
        if (pCol >= 0) {
            val bi = pRow * cols + pCol
            wallState[bi] = false; if (wallVote[bi] > 0) wallVote[bi] = 0
            if (cell[bi] == Cell.WALL) cell[bi] = Cell.OPEN
            if (realDetect) foodState[bi] = false
            if (lastTrailCol in 0 until cols && lastTrailRow in 0 until rows) {
                val pi = lastTrailRow * cols + lastTrailCol
                wallState[pi] = false; if (wallVote[pi] > 0) wallVote[pi] = 0
                if (cell[pi] == Cell.WALL) cell[pi] = Cell.OPEN
                if (realDetect) foodState[pi] = false
            }
            lastTrailCol = pCol; lastTrailRow = pRow
        }

        // --- Ghost. Key rule: a NORMAL blue ghost also has white eyes, so white never
        // means "edible" while any blue body is visible.
        //  1) blue >= 2               -> normal ghost (flee), reset confidence
        //  2) no blue + clustered eyes -> confidence goes up
        //  3) edible only after several consecutive frames; blue cancels it immediately
        val blueTotal = ghostXs.size

        // Cell with the most white (clustered eyes; ignores scattered UI white).
        var whiteCell = -1; var whiteCnt = 0
        for (i in 0 until n) if (white[i] > whiteCnt) { whiteCnt = white[i]; whiteCell = i }

        var gCol = -1; var gRow = -1; var gx = -1; var gy = -1; var edible = false

        // Almost no blue is enough to cancel: a half-hidden normal ghost left 1-2 blue
        // samples, its normal eyes then read as "edible" and the bot charged straight at it.
        if (blueTotal >= 2) {
            val ex = ghostXs.average().toInt()
            val ey = ghostYs.average().toInt()
            gx = (ex * invScale).toInt(); gy = (ey * invScale).toInt()
            gCol = ((ex - startX) / cellW).toInt().coerceIn(0, cols - 1)
            gRow = ((ey - startY) / cellH).toInt().coerceIn(0, rows - 1)
            edibleConf = 0
            ghostMissing = 0
        } else {
            // 6 consecutive frames (~0.2 s) of eyes with no blue before calling it edible.
            // A power-up lasts ~10 s, so nothing is lost, and a 2-3 frame flicker can no
            // longer trigger a false HUNT straight into a live ghost.
            if (whiteCnt >= 4) edibleConf = (edibleConf + 1).coerceAtMost(9)
            else edibleConf = (edibleConf - 2).coerceAtLeast(0)

            if (edibleConf >= 6 && whiteCell >= 0) {
                val wc = whiteCell % cols; val wr = whiteCell / cols
                var sx = 0L; var sy = 0L; var c = 0
                for (k in whiteXs.indices) {
                    val kc = ((whiteXs[k] - startX) / cellW).toInt()
                    val kr = ((whiteYs[k] - startY) / cellH).toInt()
                    if (abs(kc - wc) <= 1 && abs(kr - wr) <= 1) { sx += whiteXs[k]; sy += whiteYs[k]; c++ }
                }
                if (c > 0) {
                    val ex = (sx / c).toInt(); val ey = (sy / c).toInt()
                    gx = (ex * invScale).toInt(); gy = (ey * invScale).toInt()
                    gCol = ((ex - startX) / cellW).toInt().coerceIn(0, cols - 1)
                    gRow = ((ey - startY) / cellH).toInt().coerceIn(0, rows - 1)
                    edible = true
                    ghostMissing = 0
                }
            } else {
                // Blue dropped for an instant (or edible not confirmed yet): hold the last
                // known position for a few frames instead of flickering to -1,-1.
                ghostMissing++
                if (ghostMissing <= 8 && lastGCol >= 0) {
                    gCol = lastGCol; gRow = lastGRow; gx = lastGx; gy = lastGy
                    edible = lastEdible && edibleConf >= 6
                }
            }
        }

        if (gCol >= 0) {
            gCol = gCol.coerceIn(1, cols - 2)
            gRow = gRow.coerceIn(1, rows - 2)
            lastGCol = gCol; lastGRow = gRow; lastGx = gx; lastGy = gy; lastEdible = edible
            if (cell[gRow * cols + gCol] == Cell.WALL) cell[gRow * cols + gCol] = Cell.OPEN
        }

        // The outer frame is ALWAYS wall. Imposing it removes phantom border cells (routes
        // that left the map) and makes the map settle sooner.
        for (c in 0 until cols) { cell[c] = Cell.WALL; cell[(rows - 1) * cols + c] = Cell.WALL }
        for (r in 0 until rows) { cell[r * cols] = Cell.WALL; cell[r * cols + cols - 1] = Cell.WALL }

        // Map settled: the wall/corridor split has not changed for 12 frames, the food
        // count has stopped growing for 10 (the intro fades dots in), the board is full
        // (>= 60 dots) and the player has been seen. Then the map is latched until the
        // next level.
        var changes = 0
        val snapshot = mapSnapshot!!
        for (i in 0 until n) {
            val isWall = cell[i] == Cell.WALL
            if (snapshot[i] != isWall) { changes++; snapshot[i] = isWall }
        }
        if (changes == 0) mapStable++ else mapStable = 0
        if (abs(foodCount - readyFoodPrev) <= 3) readyFoodStable++ else readyFoodStable = 0
        readyFoodPrev = foodCount
        if (!mapReady && mapStable >= 12 && readyFoodStable >= 10 && foodCount >= 60 && pCol >= 0) mapReady = true

        // Menu / game over: forget the latched map (otherwise a grid is hallucinated over
        // the bricks). Coming back from a menu means a new game: start clean.
        val menu = !mazePresent
        if (menu) {
            mapReady = false; mapStable = 0
        } else if (wasMenu) {
            wallVote.fill(0); wallState.fill(false); everOpen.fill(false); openVote.fill(0)
            foodState.fill(false); mapStable = 0; mapReady = false
        }
        wasMenu = menu

        val ready = !menu && pCol >= 0 && foodCount >= 15

        return MazeFrame(
            cols, rows, cell, pCol, pRow, px, py, gCol, gRow, gx, gy, edible, foodCount, ready,
            startX, startY, cellW, cellH, invScale, mapReady, menu, realDetect
        )
    }
}
