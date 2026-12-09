package com.davidtorresrial.pacmanbot.core

import java.util.ArrayDeque
import java.util.PriorityQueue
import kotlin.math.abs

/**
 * Decides the next D-pad move from a [MazeFrame]. Pure Kotlin, no Android types.
 *
 * Behaviour, in priority order:
 *  1. **HUNT**: the ghost is edible, so go and eat it.
 *  2. **SEEK-POWER / ESCAPE**: the ghost is close (<= 3 corridor cells; released at > 6).
 *     Go for a power-up only if we reach it before the ghost does, otherwise run to the
 *     nearest safe cell that is not a dead end.
 *  3. **SWEEP**: cover every walkable cell at least once (food is eaten on the way),
 *     preferring long straight runs to minimise turns.
 *
 * Routing is a Dijkstra cost field computed FROM the goal, where cells near the ghost are
 * expensive. Because the field does not depend on the player's heading, two mirrored
 * routes can never make the decision oscillate.
 *
 * Most of the code is not search but robustness: the input is a noisy vision stream, so
 * decisions are taken once per cell, goals are held for a minimum time, false walls
 * expire, and the player's own trail overrides anything vision says.
 */
class PacmanAI {

    // Coverage: every non-wall cell must be visited at least once.
    private var visited: BooleanArray? = null

    // The player's trail is ground truth: if it has physically been in a cell, that cell
    // is corridor, whatever vision says. Without this, already-eaten cells (black, no dot)
    // were sometimes read as wall again and the bot invented 20-step detours.
    private var proven: BooleanArray? = null
    private var lastProvenCell = -1   // continuity check: the player does not teleport
    private var provenGap = 0
    // How many times a false wall has been placed on each cell. Capped, because a mark
    // that expires and is placed again every 5 s is an oscillator.
    private var stuckMarks: IntArray? = null

    // "Sticky" walls placed when we push against something that does not move us. They
    // EXPIRE, so a wrong mark cannot split the maze in two forever.
    private var sticky: BooleanArray? = null
    private var stickyAge: IntArray? = null
    private var lastRemaining = -1    // coverage progress watchdog
    private var noProgress = 0
    private var scols = 0
    private var srows = 0
    private var prevFood = 0
    private var readyFrames = 0

    private var committed = Move.NONE   // PLANNED step (towards the next cell on the route)
    private var heading = Move.NONE     // direction actually being sent to the D-pad
    // Turn pre-buffering: when approaching a junction where the route turns, send the
    // turn slightly early and HOLD it until it is taken (classic input buffering).
    private var preTurnDir = Move.NONE
    private var preTurnCell = -1
    private var preTurnAge = 0
    private var stuckFrames = 0
    private var fleeing = false
    private var lastDecisionCell = -1   // cell where the last decision was taken
    private var pendingCell = -1        // candidate "new" cell, must be confirmed
    private var pendingCount = 0
    private var backCell = -1           // cell we came from: no 180-degree turns

    // Food goal, kept until eaten or truly unreachable.
    private var targetCell = -1
    private var targetUnreachable = 0
    private var bannedCell = -1
    private var bannedFrames = 0
    // "Heading for this goal but not getting closer" watchdog.
    private var goalWatch = -1
    private var goalNoProgress = 0
    private var lastGoalDist = Int.MAX_VALUE

    // Escape goal, kept while fleeing so we do not retarget every frame.
    private var escGoal = -1
    // Power-up being chased (committed until eaten / unreachable).
    private var powerTarget = -1
    // Goal held for a minimum time (anti-flicker of mode/goal).
    private var heldGoal = -1
    private var heldMode = ""
    private var goalHold = 0

    /** Current route (cell indices), for the debug overlay and the live viewer. */
    var path: IntArray = IntArray(0)
        private set

    /**
     * Hold the D-pad, or is one tap enough? True only while a turn is being executed or
     * pre-buffered. Going straight one tap is enough; the pad is not held all the time.
     */
    var holdTurn = false
        private set

    /** Corridor distance ghost -> player, -1 if no ghost. Logged for calibration. */
    var dbgGhostDist = -1
        private set
    var dbgMode = "-"
        private set
    var dbgTarget = -1
        private set
    var dbgPath = ""
        private set

    private class Dir(val dx: Int, val dy: Int, val move: Move)
    private val dirs = arrayOf(
        Dir(0, -1, Move.UP), Dir(0, 1, Move.DOWN),
        Dir(-1, 0, Move.LEFT), Dir(1, 0, Move.RIGHT)
    )

    /** Proven-trail mask for the viewer: '1' = the player has really been there. */
    fun provenMask(): String = proven?.joinToString("") { if (it) "1" else "0" } ?: ""

    /** Coverage mask for the viewer: '1' = visited. */
    fun visitedMask(): String = visited?.joinToString("") { if (it) "1" else "0" } ?: ""

    /** Walkable cells not visited yet, or -1 before the first game frame. */
    fun remainingCells(f: MazeFrame): Int {
        val v = visited ?: return -1
        var c = 0
        for (i in v.indices) if (!v[i] && f.cell[i] != Cell.WALL) c++
        return c
    }

    fun solve(f: MazeFrame): Move {
        if (!f.ready || f.playerCol < 0 || f.foodCount > 185) {
            committed = Move.NONE; heading = Move.NONE; readyFrames = 0; targetCell = -1; fleeing = false
            path = IntArray(0); stuckFrames = 0; lastDecisionCell = -1
            preTurnDir = Move.NONE; preTurnCell = -1; preTurnAge = 0; holdTurn = false
            // Walls marked while we could not see the player are false: drop them, or
            // the bot walls itself in.
            sticky?.fill(false)
            return Move.NONE
        }
        val cols = f.cols
        val rows = f.rows
        if (sticky == null || scols != cols || srows != rows) {
            sticky = BooleanArray(cols * rows)
            stickyAge = IntArray(cols * rows)
            visited = BooleanArray(cols * rows)
            proven = BooleanArray(cols * rows)
            stuckMarks = IntArray(cols * rows)
            scols = cols; srows = rows; prevFood = f.foodCount
            committed = Move.NONE; stuckFrames = 0; targetCell = -1; fleeing = false
            path = IntArray(0)
        }
        val sticky = sticky!!
        val visited = visited!!
        if (f.foodCount > prevFood + 30) {   // new level: new maze
            proven!!.fill(false); stuckMarks!!.fill(0)
            lastProvenCell = -1; provenGap = 0
            sticky.fill(false); visited.fill(false); targetCell = -1; bannedCell = -1; powerTarget = -1
            path = IntArray(0); lastDecisionCell = -1
        }
        prevFood = f.foodCount
        if (bannedFrames > 0) { bannedFrames--; if (bannedFrames == 0) bannedCell = -1 }

        // Do not play until the maze is fully read and stable.
        if (!f.mapReady) {
            dbgMode = "MAPPING"; dbgTarget = -1
            committed = Move.NONE; heading = Move.NONE; holdTurn = false
            preTurnDir = Move.NONE; preTurnCell = -1; preTurnAge = 0
            path = IntArray(0); lastDecisionCell = -1
            return Move.NONE
        }
        if (readyFrames < 3) { readyFrames++; committed = Move.NONE; return Move.NONE }

        // "If there is a dot, we have not been there." Visible food corrects coverage, e.g.
        // cells carried over from the previous game. This runs BEFORE marking the player's
        // cell, so a dot being eaten right now is still marked as visited.
        for (i in 0 until cols * rows) {
            if (f.cell[i] == Cell.FOOD || f.cell[i] == Cell.POWER) visited[i] = false
        }
        visited[f.playerCell] = true

        // Permanent trail, behind three locks. Marking "corridor forever" from a bad
        // detection creates a walkable phantom cell inside a wall, and routes go through
        // walls. Only mark it if:
        //  1) the detection is real (not the held last position),
        //  2) it is not on the border (the frame is always wall),
        //  3) it is continuous with the last proven cell, unless we lost the trail for a
        //     while (respawn after death), in which case we re-anchor.
        val provenArr = proven!!
        val pIdx = f.playerCell
        val interior = f.playerCol in 1 until cols - 1 && f.playerRow in 1 until rows - 1
        provenGap++
        if (f.playerReal && interior) {
            val cont = lastProvenCell < 0 || provenGap > 30 ||
                abs(lastProvenCell % cols - f.playerCol) + abs(lastProvenCell / cols - f.playerRow) <= 1
            if (cont) {
                provenArr[pIdx] = true
                lastProvenCell = pIdx; provenGap = 0
                sticky[pIdx] = false; stickyAge!![pIdx] = 0; stuckMarks!![pIdx] = 0
            }
        }

        // Expire false walls: a wrong mark heals itself in ~5 s.
        val stickyAge = stickyAge!!
        for (i in stickyAge.indices) {
            if (stickyAge[i] > 0) {
                stickyAge[i]--
                if (stickyAge[i] == 0) sticky[i] = false
            }
        }

        // Progress watchdog: ~10 s without visiting any new cell means we walled
        // ourselves in with invented walls. Forget them and replan.
        val rem = remainingCells(f)
        if (rem != lastRemaining) { lastRemaining = rem; noProgress = 0 }
        else if (++noProgress >= 300) {
            sticky.fill(false); stickyAge.fill(0)
            bannedCell = -1; bannedFrames = 0
            targetCell = -1; path = IntArray(0)
            noProgress = 0
        }

        clearIfBoxed(f, sticky)

        val playerCell = f.playerCell
        dbgGhostDist = if (f.ghostCol >= 0) bfsDist(f, sticky, f.ghostCell)[playerCell] else -1

        // ONE DECISION PER CELL (like the original arcade game): keep the direction inside
        // a cell and replan only when ENTERING a new one. The new cell must be seen on two
        // consecutive frames, so detection jitter between cells does not count as arriving.
        if (playerCell == lastDecisionCell) {
            pendingCell = -1; pendingCount = 0
        } else if (playerCell == pendingCell) {
            pendingCount++
        } else {
            pendingCell = playerCell; pendingCount = 1
        }
        val enteredNewCell = pendingCount >= 2 && playerCell != lastDecisionCell
        val needRecompute = enteredNewCell || (committed == Move.NONE && lastDecisionCell != playerCell)

        if (needRecompute) {
            recompute(f, sticky)
            lastDecisionCell = playerCell
            pendingCell = -1; pendingCount = 0
        }

        // Unreachable in practice: the map says there is a route, but the distance to the
        // goal does not go down. If it has not decreased for ~4 s, park that goal. (Not "I
        // have been going for long": a far goal is legitimate. "I am not getting closer".)
        val gnow = dbgTarget
        if (gnow != goalWatch) {
            goalWatch = gnow; goalNoProgress = 0; lastGoalDist = Int.MAX_VALUE
        } else if (gnow >= 0) {
            val d = bfsDist(f, sticky, playerCell)[gnow]
            if (d in 0 until lastGoalDist) { lastGoalDist = d; goalNoProgress = 0 }
            else if (++goalNoProgress > 120) {
                bannedCell = gnow; bannedFrames = 300
                targetCell = -1; powerTarget = -1; escGoal = -1
                heldGoal = -1; goalHold = 0
                goalNoProgress = 0; goalWatch = -1
                path = IntArray(0)
                recompute(f, sticky)
                lastDecisionCell = playerCell
            }
        }

        // Stuck detection, measured in CELLS (pixel jitter is larger than any sensible
        // pixel threshold). Crossing a cell takes 5-8 frames; 30 frames in the same cell
        // while pushing the planned direction means a wall we did not see.
        stuckFrames++
        if (enteredNewCell) stuckFrames = 0
        if (stuckFrames >= 30 && heading == committed && committed != Move.NONE) {
            val nc = f.playerCol + dCol(committed)
            val nr = f.playerRow + dRow(committed)
            if (nc in 0 until cols && nr in 0 until rows) {
                val si = nr * cols + nc
                // Never wall a cell the player has walked through, and do not repeat the
                // mark forever (mark -> expire -> mark was an oscillator).
                if (!provenArr[si] && stuckMarks!![si] < 2) {
                    sticky[si] = true
                    stickyAge[si] = 150   // expires after ~5 s
                    stuckMarks!![si]++
                }
            }
            path = IntArray(0)
            recompute(f, sticky)
            stuckFrames = 0
        }

        dbgPath = pathToMoves(f.cols)
        return steer(f)
    }

    /**
     * Turns only at the centre of the cell, like the real game: a perpendicular turn sent
     * too early overshoots and bounces. Going straight is sent immediately.
     */
    private fun steer(f: MazeFrame): Move {
        val planned = committed
        holdTurn = false   // default: one tap is enough
        // No plan: keep going only if there is corridor ahead; never push into a wall.
        if (planned == Move.NONE) {
            if (heading != Move.NONE && !wallAhead(f, heading)) return heading
            val out = anyOpenMove(f)
            if (out != Move.NONE) { heading = out; return out }
            return Move.NONE
        }
        if (heading == Move.NONE) { heading = planned; return heading }

        // Pre-buffered turn in progress: keep holding it until the cell after the junction
        // is reached (physical proof the turn was taken), or cancel if we drifted away.
        if (preTurnDir != Move.NONE) {
            val pc = preTurnCell % f.cols; val pr = preTurnCell / f.cols
            val ac = pc + dCol(preTurnDir); val ar = pr + dRow(preTurnDir)
            val after = if (ac in 0 until f.cols && ar in 0 until f.rows) ar * f.cols + ac else -1
            val near = abs(pc - f.playerCol) + abs(pr - f.playerRow) <= 1
            preTurnAge++
            when {
                f.playerCell == after -> {
                    heading = preTurnDir; preTurnDir = Move.NONE; preTurnCell = -1; preTurnAge = 0
                }
                near && preTurnAge < 45 -> { holdTurn = true; return preTurnDir }
                else -> { preTurnDir = Move.NONE; preTurnCell = -1; preTurnAge = 0 }
            }
        }

        if (planned == heading) {
            // Going straight: already sent. But if the route turns in the next cell and we
            // are past the centre of this one, start HOLDING the turn now. `heading` is not
            // touched: it is the real direction of travel until the turn actually happens.
            val pre = lookaheadTurn(f)
            if (pre != Move.NONE) { holdTurn = true; return pre }
            return heading
        }

        val perpendicular = dCol(planned) != dCol(heading) && dRow(planned) != dRow(heading)
        if (perpendicular) {
            // Not centred yet and nothing ahead: keep going straight a bit longer.
            if (!wallAhead(f, heading) && !nearCenter(f)) return heading
        }
        heading = planned
        holdTurn = true   // turns are held until they really happen
        return heading
    }

    private fun wallAhead(f: MazeFrame, m: Move): Boolean {
        val nc = f.playerCol + dCol(m)
        val nr = f.playerRow + dRow(m)
        if (nc !in 0 until f.cols || nr !in 0 until f.rows) return true
        return !openCell(f, nr * f.cols + nc)
    }

    /** Walkable? The player's trail wins over vision. */
    private fun openCell(f: MazeFrame, i: Int): Boolean {
        val pr = proven
        if (pr != null && pr[i]) return true
        return f.cell[i] != Cell.WALL
    }

    /**
     * Pre-buffer: we are going straight to path[idx+1] and the route turns there. Once past
     * the centre of the current cell, return the turn direction so it is sent early.
     */
    private fun lookaheadTurn(f: MazeFrame): Move {
        if (path.size < 3 || heading == Move.NONE) return Move.NONE
        val idx = path.indexOf(f.playerCell)
        if (idx < 0 || idx + 2 >= path.size) return Move.NONE
        if (stepDir(path[idx], path[idx + 1], f.cols) != heading) return Move.NONE
        val d2 = stepDir(path[idx + 1], path[idx + 2], f.cols)
        if (d2 == heading) return Move.NONE
        if (!pastCenter(f)) return Move.NONE
        preTurnDir = d2; preTurnCell = path[idx + 1]; preTurnAge = 0
        return d2
    }

    private fun cellCenterX(f: MazeFrame) = f.originX * f.invScale + (f.playerCol + 0.5f) * f.cellW * f.invScale
    private fun cellCenterY(f: MazeFrame) = f.originY * f.invScale + (f.playerRow + 0.5f) * f.cellH * f.invScale

    /** In the second half of the cell, in the direction of travel. */
    private fun pastCenter(f: MazeFrame): Boolean = when (heading) {
        Move.RIGHT -> f.playerX >= cellCenterX(f)
        Move.LEFT -> f.playerX <= cellCenterX(f)
        Move.DOWN -> f.playerY >= cellCenterY(f)
        Move.UP -> f.playerY <= cellCenterY(f)
        else -> false
    }

    /**
     * Within 30% of the cell centre on the axis of travel. 45% turned almost on entering
     * the cell, before being aligned with the perpendicular corridor.
     */
    private fun nearCenter(f: MazeFrame): Boolean =
        if (dCol(heading) != 0) abs(f.playerX - cellCenterX(f)) <= f.cellW * f.invScale * 0.30f
        else abs(f.playerY - cellCenterY(f)) <= f.cellH * f.invScale * 0.30f

    /**
     * Exit when there is no route: an open neighbour, avoiding going back. If boxed in on
     * all four sides those walls are false (the player IS there), so break through one.
     */
    private fun anyOpenMove(f: MazeFrame): Move {
        var bust = Move.NONE
        for (d in dirs) {
            val nc = f.playerCol + d.dx
            val nr = f.playerRow + d.dy
            if (nc !in 0 until f.cols || nr !in 0 until f.rows) continue
            val ni = nr * f.cols + nc
            if (ni == backCell) continue
            if (openCell(f, ni)) return d.move
            if (bust == Move.NONE) bust = d.move
        }
        for (d in dirs) {
            val nc = f.playerCol + d.dx
            val nr = f.playerRow + d.dy
            if (nc !in 0 until f.cols || nr !in 0 until f.rows) continue
            if (openCell(f, nr * f.cols + nc)) return d.move
        }
        return bust
    }

    private fun recompute(f: MazeFrame, sticky: BooleanArray) {
        // Never turn around: the ghost chases, so keep moving forward. Going back is only
        // allowed out of a dead end.
        backCell = if (heading != Move.NONE) {
            val bc = f.playerCol - dCol(heading)
            val br = f.playerRow - dRow(heading)
            if (bc in 0 until f.cols && br in 0 until f.rows) br * f.cols + bc else -1
        } else -1
        if (backCell >= 0 && forwardExits(f, sticky) == 0) backCell = -1

        val goal = decideGoal(f, sticky)
        committed = routeToGoal(f, sticky, goal)
    }

    /** Exits not counting the one behind us (dead-end check). */
    private fun forwardExits(f: MazeFrame, sticky: BooleanArray): Int {
        var c = 0
        for (d in dirs) {
            val nc = f.playerCol + d.dx
            val nr = f.playerRow + d.dy
            if (nc !in 0 until f.cols || nr !in 0 until f.rows) continue
            val ni = nr * f.cols + nc
            if (ni == backCell) continue
            if (!blocked(f, sticky, ni)) c++
        }
        return c
    }

    /**
     * Keeps the same goal for a minimum time (~0.4 s) instead of re-choosing every frame.
     * Near the ghost the modes used to fight each other every frame, each with a different
     * goal, and the direction changed ten times a second. Re-chosen only if the hold
     * expires, the goal is no longer valid, or in an emergency (ghost adjacent).
     */
    private fun decideGoal(f: MazeFrame, sticky: BooleanArray): Int {
        val n = f.cols * f.rows
        val pCell = f.playerCell
        val emergency = f.ghostCol >= 0 && !f.ghostEdible &&
            bfsDist(f, sticky, f.ghostCell)[pCell] in 0..1

        if (goalHold > 0) goalHold--
        val held = heldGoal
        val heldValid = held in 0 until n && held != pCell && held != bannedCell &&
            bfsDist(f, sticky, pCell)[held] >= 0 &&
            when (heldMode) {
                MODE_SWEEP -> !visited!![held] && f.cell[held] != Cell.WALL
                MODE_SEEK_POWER -> f.cell[held] == Cell.POWER
                MODE_HUNT -> f.ghostEdible
                else -> true   // escape modes: while still reachable
            }
        if (!emergency && goalHold > 0 && heldValid) {
            dbgMode = heldMode; dbgTarget = held
            return held
        }

        val g = chooseGoalRaw(f, sticky)
        heldGoal = g; heldMode = dbgMode; goalHold = 12
        return g
    }

    private fun chooseGoalRaw(f: MazeFrame, sticky: BooleanArray): Int {
        val pCell = f.playerCell
        val n = f.cols * f.rows

        // 1) Edible ghost: hunt it.
        if (f.ghostCol >= 0 && f.ghostEdible) {
            fleeing = false; powerTarget = -1
            dbgMode = MODE_HUNT; escGoal = -1
            dbgTarget = f.ghostCell
            return f.ghostCell
        }

        // 2) Ghost close: take a power-up if we get there first, otherwise flee.
        //    Hysteresis: enter at <= 3, release at > 6.
        if (f.ghostCol >= 0) {
            val eCell = f.ghostCell
            val bd = bfsDist(f, sticky, pCell)
            val gd = bfsDist(f, sticky, eCell)
            val threat = bd[eCell] in 0..(if (fleeing) 6 else 3)
            if (threat) {
                fleeing = true
                if (powerTarget >= 0 && (f.cell[powerTarget] != Cell.POWER || bd[powerTarget] < 1)) powerTarget = -1
                if (powerTarget < 0) {
                    var pw = -1; var best = Int.MAX_VALUE
                    for (i in 0 until n) {
                        if (f.cell[i] != Cell.POWER || bd[i] < 1 || i == bannedCell) continue
                        val ghostToPower = if (gd[i] < 0) 999 else gd[i]
                        if (bd[i] < ghostToPower && bd[i] < best) { best = bd[i]; pw = i }
                    }
                    powerTarget = pw
                }
                if (powerTarget >= 0) {
                    dbgMode = MODE_SEEK_POWER; escGoal = -1; dbgTarget = powerTarget
                    return powerTarget
                }
                powerTarget = -1
                val g = escapeGoal(f, sticky)
                dbgTarget = g
                return g
            }
            fleeing = false; powerTarget = -1
        } else { fleeing = false; powerTarget = -1 }

        // 3) Ghost far away (or not visible): sweep the maze.
        dbgMode = MODE_SWEEP
        escGoal = -1
        val g = sweepGoal(f, sticky)
        dbgTarget = g
        return g
    }

    /**
     * Straight-line sweep: if the corridor ahead still has unvisited cells before the next
     * wall, target the FARTHEST of them, so the whole corridor is swept in one go and the
     * bot only turns at junctions. Never sweep towards the ghost. Otherwise fall back to
     * the nearest unvisited cell.
     */
    private fun sweepGoal(f: MazeFrame, sticky: BooleanArray): Int {
        val visited = visited!!
        val ghostSet = f.ghostCol >= 0 && !f.ghostEdible

        if (heading != Move.NONE) {
            val dc = dCol(heading); val dr = dRow(heading)
            var c = f.playerCol + dc; var r = f.playerRow + dr
            var farUnvisited = -1
            while (c in 0 until f.cols && r in 0 until f.rows) {
                val ni = r * f.cols + c
                if (blocked(f, sticky, ni)) break
                if (ghostSet && abs(c - f.ghostCol) + abs(r - f.ghostRow) <= 1) break
                if (!visited[ni]) farUnvisited = ni
                c += dc; r += dr
            }
            if (farUnvisited >= 0) return farUnvisited
        }
        return foodGoal(f, sticky)
    }

    /**
     * Locked food/coverage goal: chosen once and followed until reached. It is only dropped
     * if it stays unreachable for several frames, never because of one frame of noise.
     */
    private fun foodGoal(f: MazeFrame, sticky: BooleanArray): Int {
        val n = f.cols * f.rows
        val pCell = f.playerCell
        val visited = visited!!

        if (targetCell in 0 until n && targetCell != pCell &&
            !visited[targetCell] && f.cell[targetCell] != Cell.WALL) {
            val d = bfsDist(f, sticky, pCell, respectBack = true)
            if (d[targetCell] >= 1) { targetUnreachable = 0; return targetCell }
            targetUnreachable++
            if (targetUnreachable < 8) return targetCell   // tolerate wall flicker
            // Park it temporarily instead of marking it visited, which would exclude it
            // from coverage forever even if the blocking wall turned out to be false.
            bannedCell = targetCell
            bannedFrames = 120
        }

        // New goal, forward by default. Turning around is only worth it if it saves 3+ cells.
        targetUnreachable = 0
        var dist = bfsDist(f, sticky, pCell, respectBack = true)
        var best = pickTarget(f, sticky, dist)
        val fwdCost = if (best >= 0) dist[best] else Int.MAX_VALUE

        if (fwdCost > 4) {
            val free = bfsDist(f, sticky, pCell)
            val bestFree = pickTarget(f, sticky, free)
            if (bestFree >= 0 && free[bestFree] + 3 < fwdCost) {
                backCell = -1
                dist = free; best = bestFree
            }
        }

        // Nothing left to visit: pick up any stray food vision may have missed.
        if (best < 0) {
            backCell = -1
            val free = bfsDist(f, sticky, pCell)
            var bd = Int.MAX_VALUE
            for (i in 0 until n) {
                if ((f.cell[i] == Cell.FOOD || f.cell[i] == Cell.POWER) && i != bannedCell &&
                    free[i] in 1 until bd) {
                    bd = free[i]; best = i
                }
            }
        }

        // Last resort: unvisited cells exist but none is reachable, so we walled ourselves
        // in with false sticky walls. Drop them and retry.
        if (best < 0) {
            var pending = false
            for (i in 0 until n) if (!visited[i] && f.cell[i] != Cell.WALL) { pending = true; break }
            if (pending) {
                sticky.fill(false)
                val free = bfsDist(f, sticky, pCell)
                best = pickTarget(f, sticky, free)
            }
        }

        targetCell = best
        return targetCell
    }

    /**
     * Scores unvisited cells. Distance dominates (x10); ties are broken by visible food,
     * by unexplored neighbours (dive into virgin areas instead of picking at them), by
     * staying aligned with the current corridor, and by distance from the ghost.
     */
    private fun pickTarget(f: MazeFrame, sticky: BooleanArray, dist: IntArray): Int {
        val cols = f.cols
        val n = cols * f.rows
        val visited = visited!!
        val gDist = if (f.ghostCol >= 0 && !f.ghostEdible) bfsDist(f, sticky, f.ghostCell) else null

        var best = -1
        var bestScore = Double.NEGATIVE_INFINITY

        for (i in 0 until n) {
            if (visited[i] || f.cell[i] == Cell.WALL || dist[i] < 1 || i == bannedCell) continue

            var score = -dist[i] * 10.0
            if (f.cell[i] == Cell.FOOD || f.cell[i] == Cell.POWER) score += 1.0

            var virgin = 0
            val ic = i % cols; val ir = i / cols
            for (d in dirs) {
                val nc = ic + d.dx; val nr = ir + d.dy
                if (nc !in 0 until cols || nr !in 0 until f.rows) continue
                val ni = nr * cols + nc
                if (!visited[ni] && f.cell[ni] != Cell.WALL) virgin++
            }
            score += virgin * 2.0

            if (committed != Move.NONE) {
                val dc = ic - f.playerCol
                val dr = ir - f.playerRow
                val curDc = dCol(committed)
                val curDr = dRow(committed)
                if ((dc > 0 && curDc > 0 && dr == 0) || (dc < 0 && curDc < 0 && dr == 0) ||
                    (dr > 0 && curDr > 0 && dc == 0) || (dr < 0 && curDr < 0 && dc == 0)) {
                    score += 3.0
                }
            }

            if (gDist != null) {
                val gd = if (gDist[i] < 0) 99 else gDist[i]
                // Prefer cells far from the ghost. This also breaks the tie at game start,
                // where every neighbour is at distance 1 and the top-most used to win.
                score += minOf(gd, 10) * 2.5
                if (gd <= 3) score -= (4 - gd) * 30.0
            }

            if (score > bestScore) { bestScore = score; best = i }
        }
        return best
    }

    /** Escape: a nearby power-up we reach first, else a persistent safe cell, never a dead end. */
    private fun escapeGoal(f: MazeFrame, sticky: BooleanArray): Int {
        val n = f.cols * f.rows
        val gDist = bfsDist(f, sticky, f.ghostCell)
        val pDist = bfsDist(f, sticky, f.playerCell)
        val pCell = f.playerCell
        val myG = gDist[pCell].let { if (it < 0) 0 else it }

        var power = -1
        var bestPd = Int.MAX_VALUE
        for (i in 0 until n) {
            if (f.cell[i] == Cell.POWER && pDist[i] in 0..6 && i != bannedCell) {
                val gdi = if (gDist[i] < 0) 999 else gDist[i]
                if (pDist[i] < gdi && pDist[i] < bestPd) { bestPd = pDist[i]; power = i }
            }
        }
        if (power >= 0) { dbgMode = MODE_ESCAPE_POWER; escGoal = power; return power }

        dbgMode = MODE_ESCAPE
        // Keep the previous refuge while it is still safe and reachable.
        if (escGoal in 0 until n && escGoal != pCell && pDist[escGoal] >= 0 &&
            (gDist[escGoal].let { if (it < 0) 999 else it }) >= myG + 3) {
            return escGoal
        }
        // New refuge: nearest cell at least 3 farther from the ghost, with 2+ exits.
        var esc = -1
        var bestP = Int.MAX_VALUE
        for (i in 0 until n) {
            if (pDist[i] < 0) continue
            val g = if (gDist[i] < 0) 999 else gDist[i]
            if (g >= myG + 3 && exits(f, sticky, i) >= 2 && pDist[i] < bestP) { bestP = pDist[i]; esc = i }
        }
        if (esc < 0) {   // no refuge: simply the reachable cell farthest from the ghost
            var bestG = -1
            for (i in 0 until n) {
                if (pDist[i] < 0) continue
                val g = if (gDist[i] < 0) 999 else gDist[i]
                if (g > bestG) { bestG = g; esc = i }
            }
        }
        escGoal = esc
        return esc
    }

    /**
     * Downhill routing on a cost field computed from the goal. Ties are broken by the
     * fixed order of [dirs], NOT by heading, so the same cell always gives the same answer
     * and two mirrored routes cannot make the bot oscillate. Also fills [path].
     */
    private fun routeToGoal(f: MazeFrame, sticky: BooleanArray, goal: Int): Move {
        if (goal < 0) return anyOpen(f, sticky)
        val pCell = f.playerCell
        if (goal == pCell) return anyOpen(f, sticky)

        // Cost, not distance: between two routes to the same place the one farther from the
        // ghost always wins. An edible ghost is not scary.
        val gDist = if (f.ghostCol >= 0 && !f.ghostEdible) bfsDist(f, sticky, f.ghostCell) else null
        val costFromGoal = costFromGoal(f, sticky, goal, gDist)
        if (costFromGoal[pCell] < 0) { path = IntArray(0); return anyOpen(f, sticky) }

        var bestMove = Move.NONE
        var bestCost = Int.MAX_VALUE
        for (d in dirs) {
            val nc = f.playerCol + d.dx
            val nr = f.playerRow + d.dy
            if (nc !in 0 until f.cols || nr !in 0 until f.rows) continue
            val ni = nr * f.cols + nc
            if (blocked(f, sticky, ni)) continue
            val nd = costFromGoal[ni]
            if (nd in 0 until bestCost) { bestCost = nd; bestMove = d.move }
        }
        if (bestMove == Move.NONE) return anyOpen(f, sticky)

        rebuildPath(f, sticky, pCell, goal, costFromGoal)
        return bestMove
    }

    /** Follows the cost gradient from start to goal (for the viewer / pre-buffering). */
    private fun rebuildPath(f: MazeFrame, sticky: BooleanArray, start: Int, goal: Int, cost: IntArray) {
        val cols = f.cols; val rows = f.rows
        val list = ArrayList<Int>(); var cur = start; var guard = 0
        list.add(cur)
        while (cur != goal && guard++ < cols * rows) {
            val cc = cur % cols; val cr = cur / cols
            var next = -1; var nd = cost[cur]
            for (d in dirs) {
                val xc = cc + d.dx; val xr = cr + d.dy
                if (xc !in 0 until cols || xr !in 0 until rows) continue
                val ni = xr * cols + xc
                if (blocked(f, sticky, ni)) continue
                if (cost[ni] in 0 until nd) { nd = cost[ni]; next = ni }
            }
            if (next < 0) break
            list.add(next); cur = next
        }
        path = list.toIntArray()
    }

    private fun pathToMoves(cols: Int): String {
        if (path.size < 2) return "(no route)"
        val sb = StringBuilder()
        for (i in 1 until path.size) {
            val a = path[i - 1]; val b = path[i]
            sb.append(
                when {
                    b % cols < a % cols -> "L"
                    b % cols > a % cols -> "R"
                    b / cols < a / cols -> "U"
                    else -> "D"
                }
            )
        }
        return sb.toString()
    }

    /**
     * Cost of stepping on a cell: 1 far from the ghost, much more close to it. With
     * radius 6 and cost 8, brushing past the ghost costs as much as a 41-cell detour, so
     * the far route always wins. It is a finite cost, not a wall: if the only way is past
     * the ghost, the bot can still take it.
     */
    private fun ghostFear(i: Int, gDist: IntArray?): Int {
        if (gDist == null) return 1
        val g = gDist[i]
        if (g < 0 || g >= FEAR_RADIUS) return 1
        return 1 + (FEAR_RADIUS - g) * FEAR_COST
    }

    /** Dijkstra from the goal with [ghostFear] costs (285 cells: negligible). */
    private fun costFromGoal(f: MazeFrame, sticky: BooleanArray, goal: Int, gDist: IntArray?): IntArray {
        val cols = f.cols
        val rows = f.rows
        val n = cols * rows
        val cost = IntArray(n) { -1 }
        val done = BooleanArray(n)
        val pq = PriorityQueue<Long>()   // (cost << 20) | cell, ordered by cost
        cost[goal] = ghostFear(goal, gDist)
        pq.add((cost[goal].toLong() shl 20) or goal.toLong())
        while (pq.isNotEmpty()) {
            val cur = (pq.poll() and 0xFFFFFL).toInt()
            if (done[cur]) continue
            done[cur] = true
            val cc = cur % cols
            val cr = cur / cols
            for (d in dirs) {
                val nc = cc + d.dx
                val nr = cr + d.dy
                if (nc !in 0 until cols || nr !in 0 until rows) continue
                val ni = nr * cols + nc
                if (blocked(f, sticky, ni)) continue
                val nd = cost[cur] + ghostFear(ni, gDist)
                if (cost[ni] < 0 || nd < cost[ni]) {
                    cost[ni] = nd
                    pq.add((nd.toLong() shl 20) or ni.toLong())
                }
            }
        }
        return cost
    }

    /** BFS distances. [respectBack] forbids the first step backwards (no U-turn goals). */
    private fun bfsDist(f: MazeFrame, sticky: BooleanArray, start: Int, respectBack: Boolean = false): IntArray {
        val cols = f.cols
        val rows = f.rows
        val dist = IntArray(cols * rows) { -1 }
        dist[start] = 0
        val q = ArrayDeque<Int>()
        q.add(start)
        while (q.isNotEmpty()) {
            val cur = q.poll()
            val cc = cur % cols
            val cr = cur / cols
            for (d in dirs) {
                val nc = cc + d.dx
                val nr = cr + d.dy
                if (nc !in 0 until cols || nr !in 0 until rows) continue
                val ni = nr * cols + nc
                if (respectBack && cur == start && ni == backCell) continue
                if (dist[ni] != -1 || blocked(f, sticky, ni)) continue
                dist[ni] = dist[cur] + 1
                q.add(ni)
            }
        }
        return dist
    }

    private fun exits(f: MazeFrame, sticky: BooleanArray, i: Int): Int {
        val cc = i % f.cols
        val cr = i / f.cols
        var c = 0
        for (d in dirs) {
            val nc = cc + d.dx
            val nr = cr + d.dy
            if (nc in 0 until f.cols && nr in 0 until f.rows && !blocked(f, sticky, nr * f.cols + nc)) c++
        }
        return c
    }

    private fun anyOpen(f: MazeFrame, sticky: BooleanArray): Move {
        val cols = f.cols
        // Inertia: keep the current direction if it is open.
        if (heading != Move.NONE) {
            val nc = f.playerCol + dCol(heading)
            val nr = f.playerRow + dRow(heading)
            if (nc in 0 until cols && nr in 0 until f.rows && !blocked(f, sticky, nr * cols + nc)) return heading
        }
        for (d in dirs) {
            val nc = f.playerCol + d.dx
            val nr = f.playerRow + d.dy
            if (nc !in 0 until cols || nr !in 0 until f.rows) continue
            val ni = nr * cols + nc
            if (ni == backCell) continue
            if (!blocked(f, sticky, ni)) return d.move
        }
        for (d in dirs) {
            val nc = f.playerCol + d.dx
            val nr = f.playerRow + d.dy
            if (nc !in 0 until cols || nr !in 0 until f.rows) continue
            if (!blocked(f, sticky, nr * cols + nc)) return d.move
        }
        return Move.NONE
    }

    private fun clearIfBoxed(f: MazeFrame, sticky: BooleanArray) {
        var openN = 0
        for (d in dirs) {
            val nc = f.playerCol + d.dx
            val nr = f.playerRow + d.dy
            if (nc in 0 until f.cols && nr in 0 until f.rows && !blocked(f, sticky, nr * f.cols + nc)) openN++
        }
        if (openN == 0) {
            for (d in dirs) {
                val nc = f.playerCol + d.dx
                val nr = f.playerRow + d.dy
                if (nc in 0 until f.cols && nr in 0 until f.rows) sticky[nr * f.cols + nc] = false
            }
        }
    }

    /**
     * The ghost is NOT a wall. When it was, a ghost sitting in the only corridor linking
     * the top row made the whole maze "unreachable". It is avoided through costs and the
     * escape mode instead.
     */
    private fun blocked(f: MazeFrame, sticky: BooleanArray, i: Int): Boolean {
        val pr = proven
        if (pr != null && pr[i]) return false
        return sticky[i] || f.cell[i] == Cell.WALL
    }

    private fun stepDir(start: Int, next: Int, cols: Int): Move {
        val sc = start % cols; val sr = start / cols
        val nc = next % cols; val nr = next / cols
        return when {
            nc < sc -> Move.LEFT
            nc > sc -> Move.RIGHT
            nr < sr -> Move.UP
            else -> Move.DOWN
        }
    }

    private fun dCol(m: Move) = when (m) { Move.LEFT -> -1; Move.RIGHT -> 1; else -> 0 }
    private fun dRow(m: Move) = when (m) { Move.UP -> -1; Move.DOWN -> 1; else -> 0 }

    companion object {
        const val MODE_SWEEP = "SWEEP"
        const val MODE_HUNT = "HUNT"
        const val MODE_SEEK_POWER = "SEEK-POWER"
        const val MODE_ESCAPE = "ESCAPE"
        const val MODE_ESCAPE_POWER = "ESCAPE-POWER"
        private const val FEAR_RADIUS = 6   // beyond this the ghost no longer affects routes
        private const val FEAR_COST = 8     // extra cost per cell of closeness
    }
}
