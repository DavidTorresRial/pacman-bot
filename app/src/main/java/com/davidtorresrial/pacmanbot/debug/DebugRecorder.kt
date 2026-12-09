package com.davidtorresrial.pacmanbot.debug

import android.graphics.Bitmap
import android.os.Handler
import android.util.Log
import com.davidtorresrial.pacmanbot.core.Cell
import com.davidtorresrial.pacmanbot.core.MazeFrame
import com.davidtorresrial.pacmanbot.core.MazeVision
import com.davidtorresrial.pacmanbot.core.Move
import com.davidtorresrial.pacmanbot.core.PacmanAI
import com.davidtorresrial.pacmanbot.core.Point
import java.io.File
import java.io.FileOutputStream

/**
 * Writes everything needed to debug a session to the app's external files directory,
 * where the PC viewer (`webviewer/server.js`) reads it over adb:
 *
 * | file              | what                                                    | rate     |
 * |-------------------|---------------------------------------------------------|----------|
 * | `LIVE.json`       | full bot state: grid, sprites, mode, goal, route        | ~8 Hz    |
 * | `LIVE.png`        | raw screenshot                                          | ~3 Hz    |
 * | `MASTER_ROUTE.png`| screenshot + overlay ([DebugRenderer.overlay])          | every 3 s|
 * | `shot_N` `map_N`  | rolling buffer of 20 screenshots + logical maps         | every 3 s|
 * | `lost_N.png`      | the exact frame where tracking lost the player          | on event |
 * | `CALIB.jsonl`     | one line per D-pad press with the full decision context | per press|
 * | `calib/cN.png`    | screenshot of "interesting" presses                     | on event |
 *
 * All disk work happens on [io]; files are written atomically (tmp + rename) so the
 * viewer never reads half a file. Bitmaps are copied on the analysis thread because the
 * capture bitmap is reused every frame.
 */
class DebugRecorder(
    private val dir: () -> File?,
    private val io: Handler,
    private val vision: MazeVision,
    private val ai: PacmanAI
) {
    private val trail = ArrayList<Point>()
    private var lastStateAt = 0L
    private var lastLiveShotAt = 0L
    private var liveShotBusy = false
    private var lastDebugAt = 0L
    private var debugCount = 0
    private var lostCount = 0

    private var pressCount = 0
    private var lastPressAt = 0L
    private var lastLoggedMode = ""
    private var calibShots = 0
    private var sessionMarked = false

    /** Called once per analysed frame. [scale] maps real-screen pixels back to the capture. */
    fun onFrame(shot: Bitmap, frame: MazeFrame, move: Move, scale: Float) {
        if (frame.playerCol >= 0) {
            synchronized(trail) {
                trail.add(Point((frame.playerX * scale).toInt(), (frame.playerY * scale).toInt()))
                if (trail.size > TRAIL_MAX) trail.removeAt(0)
            }
        }
        if (vision.lostFrames == 6) saveLostShot(shot)
        emitLive(shot, frame, move)
        maybeSaveDebug(shot, frame)
    }

    private fun emitLive(shot: Bitmap, frame: MazeFrame, move: Move) {
        val now = System.currentTimeMillis()

        if (now - lastStateAt >= 120L) {
            lastStateAt = now
            val json = stateJson(frame, move, now)
            io.post {
                try {
                    val d = dir() ?: return@post
                    val tmp = File(d, "LIVE.json.tmp")
                    tmp.writeText(json)
                    tmp.renameTo(File(d, "LIVE.json"))
                } catch (e: Exception) { Log.e(TAG, "LIVE.json", e) }
            }
        }

        if (now - lastLiveShotAt >= 300L && !liveShotBusy) {
            lastLiveShotAt = now
            liveShotBusy = true
            val copy = shot.copy(shot.config ?: Bitmap.Config.ARGB_8888, false)
            io.post {
                try {
                    val d = dir() ?: return@post
                    val tmp = File(d, "LIVE.png.tmp")
                    savePng(copy, tmp)
                    tmp.renameTo(File(d, "LIVE.png"))
                } catch (e: Exception) {
                    Log.e(TAG, "LIVE.png", e)
                } finally { copy.recycle(); liveShotBusy = false }
            }
        }
    }

    private fun stateJson(f: MazeFrame, move: Move, now: Long): String {
        val cols = f.cols
        val sb = StringBuilder(900)
        sb.append("{\"t\":").append(now)
        sb.append(",\"cols\":").append(cols).append(",\"rows\":").append(f.rows)
        sb.append(",\"cell\":\"").apply { for (v in f.cell) append(v) }.append('"')
        sb.append(",\"pcol\":").append(f.playerCol).append(",\"prow\":").append(f.playerRow)
        sb.append(",\"gcol\":").append(f.ghostCol).append(",\"grow\":").append(f.ghostRow)
        sb.append(",\"edible\":").append(f.ghostEdible)
        sb.append(",\"px\":").append(f.playerX).append(",\"py\":").append(f.playerY)
        sb.append(",\"gx\":").append(f.ghostX).append(",\"gy\":").append(f.ghostY)
        sb.append(",\"ox\":").append(f.originX).append(",\"oy\":").append(f.originY)
        sb.append(",\"cw\":").append(f.cellW).append(",\"ch\":").append(f.cellH)
        sb.append(",\"samples\":").append(vision.playerSamples).append(",\"best\":").append(vision.playerBestCell)
        sb.append(",\"mode\":\"").append(ai.dbgMode).append('"')
        sb.append(",\"tcol\":").append(if (ai.dbgTarget >= 0) ai.dbgTarget % cols else -1)
        sb.append(",\"trow\":").append(if (ai.dbgTarget >= 0) ai.dbgTarget / cols else -1)
        sb.append(",\"move\":\"").append(move).append('"')
        sb.append(",\"food\":").append(f.foodCount)
        sb.append(",\"lost\":").append(vision.lostFrames)
        sb.append(",\"mapReady\":").append(f.mapReady)
        sb.append(",\"menu\":").append(f.menu)
        sb.append(",\"ver\":").append(BUILD_VER)
        sb.append(",\"pending\":").append(ai.remainingCells(f))
        sb.append(",\"ghostDist\":").append(ai.dbgGhostDist)
        sb.append(",\"hold\":").append(ai.holdTurn)
        sb.append(",\"real\":").append(f.playerReal)
        sb.append(",\"visited\":\"").append(ai.visitedMask()).append('"')
        sb.append(",\"proven\":\"").append(ai.provenMask()).append('"')
        sb.append(",\"path\":[").append(ai.path.joinToString(",")).append("]}")
        return sb.toString()
    }

    private fun saveLostShot(shot: Bitmap) {
        val copy = shot.copy(shot.config ?: Bitmap.Config.ARGB_8888, false)
        val idx = lostCount++ % 6
        io.post {
            try {
                val d = dir() ?: return@post
                savePng(copy, File(d, "lost_$idx.png"))
                Log.w(TAG, "Player lost -> saved lost_$idx.png")
            } catch (e: Exception) {
                Log.e(TAG, "lost shot", e)
            } finally { copy.recycle() }
        }
    }

    private fun maybeSaveDebug(shot: Bitmap, frame: MazeFrame) {
        val now = System.currentTimeMillis()
        if (now - lastDebugAt < 3000L) return
        lastDebugAt = now

        val copy = shot.copy(shot.config ?: Bitmap.Config.ARGB_8888, false)
        val path = ai.path.copyOf()
        val trailCopy = synchronized(trail) { trail.toList() }
        val mode = ai.dbgMode
        val target = ai.dbgTarget
        val moves = ai.dbgPath

        io.post {
            try {
                val d = dir() ?: return@post
                val idx = debugCount++ % 20
                savePng(copy, File(d, "shot_$idx.png"))
                DebugRenderer.overlay(copy, frame, path, trailCopy, mode, target, moves).also {
                    savePng(it, File(d, "MASTER_ROUTE.png")); it.recycle()
                }
                DebugRenderer.map(frame, path, moves.firstOrNull()).also {
                    savePng(it, File(d, "map_$idx.png")); it.recycle()
                }
            } catch (e: Exception) {
                Log.e(TAG, "debug images", e)
            } finally { copy.recycle() }
        }
    }

    /**
     * Calibration log: ONE JSON line per D-pad press with the whole context of that
     * decision: player (cell, pixels, real or held), ghost and its real corridor distance,
     * remaining power-ups, mode, goal, route, tap or hold, and the full map as the AI saw
     * it. Comparing consecutive lines shows exactly which cells flipped wall/corridor, which
     * is what explains a route to the same goal measuring 10 steps and then 39.
     * "Interesting" presses (mode change, ghost within 3, edible ghost, player lost, every
     * 10th) also save the screenshot under the same number, so a whole game can be
     * replayed and calibrated afterwards.
     */
    fun onPress(move: Move, hold: Boolean, f: MazeFrame, shot: Bitmap?) {
        val n = ++pressCount
        val now = System.currentTimeMillis()
        val dt = if (lastPressAt == 0L) 0L else now - lastPressAt
        lastPressAt = now

        val powers = buildString {
            append('[')
            var k = 0
            for (i in f.cell.indices) if (f.cell[i] == Cell.POWER) {
                if (k++ > 0) append(',')
                append('[').append(i % f.cols).append(',').append(i / f.cols).append(']')
            }
            append(']')
        }

        val interesting = ai.dbgMode != lastLoggedMode || f.ghostEdible ||
            ai.dbgGhostDist in 0..3 || vision.lostFrames > 0 || n % 10 == 0
        lastLoggedMode = ai.dbgMode
        val shotName = if (interesting && shot != null) "c$n.png" else ""

        val tc = if (ai.dbgTarget >= 0) ai.dbgTarget % f.cols else -1
        val tr = if (ai.dbgTarget >= 0) ai.dbgTarget / f.cols else -1
        val line = StringBuilder(480)
            .append("{\"n\":").append(n).append(",\"t\":").append(now).append(",\"dt\":").append(dt)
            .append(",\"act\":\"").append(if (move == Move.NONE) "RELEASE" else move.toString())
            .append("\",\"hold\":").append(hold)
            .append(",\"mode\":\"").append(ai.dbgMode).append('"')
            .append(",\"goal\":[").append(tc).append(',').append(tr).append(']')
            .append(",\"p\":[").append(f.playerCol).append(',').append(f.playerRow).append(']')
            .append(",\"ppx\":[").append(f.playerX).append(',').append(f.playerY).append(']')
            .append(",\"real\":").append(f.playerReal).append(",\"lost\":").append(vision.lostFrames)
            .append(",\"g\":[").append(f.ghostCol).append(',').append(f.ghostRow).append(']')
            .append(",\"gpx\":[").append(f.ghostX).append(',').append(f.ghostY).append(']')
            .append(",\"edible\":").append(f.ghostEdible).append(",\"ghostDist\":").append(ai.dbgGhostDist)
            .append(",\"powers\":").append(powers)
            .append(",\"food\":").append(f.foodCount).append(",\"pending\":").append(ai.remainingCells(f))
            .append(",\"ready\":").append(f.mapReady)
            .append(",\"route\":\"").append(ai.dbgPath).append('"')
            .append(",\"cell\":\"").apply { for (v in f.cell) append(v) }.append('"')
            .append(",\"proven\":\"").append(ai.provenMask()).append('"')
            .append(",\"shot\":\"").append(shotName).append("\"}")
            .toString()

        Log.d(TAG, "PRESS $line")

        val copy = if (shotName.isNotEmpty() && shot != null)
            shot.copy(shot.config ?: Bitmap.Config.ARGB_8888, false) else null
        val markSession = !sessionMarked
        sessionMarked = true

        io.post {
            try {
                val d = dir() ?: return@post
                val cf = File(d, "CALIB.jsonl")
                if (cf.length() > 12_000_000L) cf.delete()   // do not fill the phone
                if (markSession) cf.appendText("{\"session\":$now,\"ver\":$BUILD_VER}\n")
                cf.appendText(line + "\n")
                if (copy != null) {
                    val cd = File(d, "calib").apply { mkdirs() }
                    savePng(copy, File(cd, shotName))
                    copy.recycle()
                    if (++calibShots % 50 == 0) pruneOldest(cd, keep = 300)
                }
            } catch (e: Exception) {
                Log.e(TAG, "CALIB.jsonl", e)
            }
        }
    }

    private fun pruneOldest(d: File, keep: Int) {
        val files = d.listFiles() ?: return
        if (files.size <= keep) return
        files.sortBy { it.lastModified() }
        for (i in 0 until files.size - keep) files[i].delete()
    }

    private fun savePng(bmp: Bitmap, file: File) {
        FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.PNG, 90, it) }
    }

    companion object {
        private const val TAG = "PacmanBot"
        private const val TRAIL_MAX = 50
        /**
         * Build number, bumped on every behaviour change. It is written to LIVE.json and
         * CALIB.jsonl, so every log says which code produced it (17 builds during development).
         */
        const val BUILD_VER = 18
    }
}
