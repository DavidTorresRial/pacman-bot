package com.davidtorresrial.pacmanbot.debug

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import com.davidtorresrial.pacmanbot.core.Cell
import com.davidtorresrial.pacmanbot.core.MazeFrame
import com.davidtorresrial.pacmanbot.core.Point

/**
 * Draws what the bot sees and plans. These images were the main debugging tool: if the
 * grid does not line up with the maze, or the planned route disagrees with the real trail,
 * it is visible at a glance.
 */
object DebugRenderer {

    /**
     * Everything drawn on top of the real screenshot, scaled by [z]:
     *  - orange fill: cells classified as WALL; red dot / magenta disc: food / power-up
     *  - cyan line: the route the bot PLANS to follow
     *  - white line: the trail the player REALLY followed
     *  - green box: player, blue box: ghost (white when edible), yellow cross: goal
     */
    fun overlay(
        shot: Bitmap, f: MazeFrame, path: IntArray, trail: List<Point>,
        mode: String, target: Int, moves: String, z: Float = 2f
    ): Bitmap {
        val out = Bitmap.createBitmap((shot.width * z).toInt(), (shot.height * z).toInt(), Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawBitmap(shot, null, RectF(0f, 0f, out.width.toFloat(), out.height.toFloat()), null)

        val ox = f.originX * z
        val oy = f.originY * z
        val cw = f.cellW * z
        val ch = f.cellH * z
        fun cx(col: Int) = ox + (col + 0.5f) * cw
        fun cy(row: Int) = oy + (row + 0.5f) * ch
        val p = Paint().apply { isAntiAlias = true }

        p.style = Paint.Style.FILL
        for (r in 0 until f.rows) for (col in 0 until f.cols) {
            val x = ox + col * cw
            val y = oy + r * ch
            when (f.cell[r * f.cols + col]) {
                Cell.WALL -> { p.color = Color.argb(90, 255, 140, 0); c.drawRect(x, y, x + cw, y + ch, p) }
                Cell.FOOD -> { p.color = Color.argb(230, 255, 60, 60); c.drawCircle(cx(col), cy(r), cw * 0.16f, p) }
                Cell.POWER -> { p.color = Color.argb(230, 255, 0, 220); c.drawCircle(cx(col), cy(r), cw * 0.3f, p) }
            }
        }
        p.style = Paint.Style.STROKE
        p.strokeWidth = 1f
        p.color = Color.argb(70, 200, 200, 200)
        for (col in 0..f.cols) c.drawLine(ox + col * cw, oy, ox + col * cw, oy + f.rows * ch, p)
        for (r in 0..f.rows) c.drawLine(ox, oy + r * ch, ox + f.cols * cw, oy + r * ch, p)

        p.color = Color.WHITE
        p.strokeWidth = 3f
        for (i in 1 until trail.size) {
            c.drawLine(trail[i - 1].x * z, trail[i - 1].y * z, trail[i].x * z, trail[i].y * z, p)
        }

        p.color = Color.rgb(0, 230, 255)
        p.strokeWidth = 5f
        for (i in 1 until path.size) {
            val a = path[i - 1]; val b = path[i]
            c.drawLine(cx(a % f.cols), cy(a / f.cols), cx(b % f.cols), cy(b / f.cols), p)
        }
        p.style = Paint.Style.FILL
        for (cell in path) c.drawCircle(cx(cell % f.cols), cy(cell / f.cols), 3f, p)

        p.style = Paint.Style.STROKE
        p.strokeWidth = 4f
        if (f.playerCol >= 0) {
            p.color = Color.rgb(60, 255, 60)
            c.drawRect(ox + f.playerCol * cw, oy + f.playerRow * ch, ox + (f.playerCol + 1) * cw, oy + (f.playerRow + 1) * ch, p)
        }
        if (f.ghostCol >= 0) {
            p.color = if (f.ghostEdible) Color.WHITE else Color.rgb(60, 160, 255)
            c.drawRect(ox + f.ghostCol * cw, oy + f.ghostRow * ch, ox + (f.ghostCol + 1) * cw, oy + (f.ghostRow + 1) * ch, p)
        }
        if (target in 0 until f.cols * f.rows) {
            p.color = Color.YELLOW
            val tc = target % f.cols; val tr = target / f.cols
            c.drawLine(ox + tc * cw, oy + tr * ch, ox + (tc + 1) * cw, oy + (tr + 1) * ch, p)
            c.drawLine(ox + (tc + 1) * cw, oy + tr * ch, ox + tc * cw, oy + (tr + 1) * ch, p)
        }

        // Status header.
        p.style = Paint.Style.FILL
        p.color = Color.argb(190, 0, 0, 0)
        c.drawRect(0f, 0f, out.width.toFloat(), 74f, p)
        p.color = Color.WHITE
        p.textSize = 22f
        val tCol = if (target >= 0) target % f.cols else -1
        val tRow = if (target >= 0) target / f.cols else -1
        c.drawText("mode=$mode  food=${f.foodCount}  ready=${f.ready}", 8f, 24f, p)
        c.drawText("player=(${f.playerCol},${f.playerRow})  ghost=(${f.ghostCol},${f.ghostRow})  goal=($tCol,$tRow)", 8f, 48f, p)
        c.drawText("route=${if (moves.length > 46) moves.substring(0, 46) + "..." else moves}", 8f, 70f, p)
        return out
    }

    /** The logical map alone, 16 px per cell: black corridor, gold wall, dots, sprites, route. */
    fun map(f: MazeFrame, path: IntArray, firstStep: Char?): Bitmap {
        val cs = 16
        val bmp = Bitmap.createBitmap(f.cols * cs, f.rows * cs, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint().apply { isAntiAlias = true }

        for (r in 0 until f.rows) for (c in 0 until f.cols) {
            val v = f.cell[r * f.cols + c]
            val x = (c * cs).toFloat()
            val y = (r * cs).toFloat()
            paint.color = if (v == Cell.WALL) Color.rgb(243, 174, 0) else Color.rgb(12, 12, 12)
            canvas.drawRect(x, y, x + cs, y + cs, paint)
            if (v == Cell.FOOD) {
                paint.color = Color.rgb(230, 30, 30)
                canvas.drawCircle(x + cs / 2f, y + cs / 2f, cs / 5f, paint)
            } else if (v == Cell.POWER) {
                paint.color = Color.rgb(255, 0, 220)
                canvas.drawCircle(x + cs / 2f, y + cs / 2f, cs / 3f, paint)
            }
        }

        paint.color = Color.CYAN
        paint.strokeWidth = 5f
        for (i in 1 until path.size) {
            val c1 = path[i - 1] % f.cols; val r1 = path[i - 1] / f.cols
            val c2 = path[i] % f.cols; val r2 = path[i] / f.cols
            canvas.drawLine(c1 * cs + cs / 2f, r1 * cs + cs / 2f, c2 * cs + cs / 2f, r2 * cs + cs / 2f, paint)
            canvas.drawCircle(c2 * cs + cs / 2f, r2 * cs + cs / 2f, 3f, paint)
        }

        if (f.playerCol >= 0) {
            paint.color = Color.rgb(60, 220, 60)
            canvas.drawRect(f.playerCol * cs + 2f, f.playerRow * cs + 2f, (f.playerCol + 1) * cs - 2f, (f.playerRow + 1) * cs - 2f, paint)
            paint.color = Color.WHITE
            val cx = f.playerCol * cs + cs / 2f; val cy = f.playerRow * cs + cs / 2f
            when (firstStep) {
                'U' -> canvas.drawLine(cx, cy, cx, cy - cs, paint)
                'D' -> canvas.drawLine(cx, cy, cx, cy + cs, paint)
                'L' -> canvas.drawLine(cx, cy, cx - cs, cy, paint)
                'R' -> canvas.drawLine(cx, cy, cx + cs, cy, paint)
            }
        }
        if (f.ghostCol >= 0) {
            paint.color = if (f.ghostEdible) Color.rgb(240, 240, 240) else Color.rgb(60, 160, 255)
            canvas.drawRect(f.ghostCol * cs + 4f, f.ghostRow * cs + 4f, (f.ghostCol + 1) * cs - 4f, (f.ghostRow + 1) * cs - 4f, paint)
        }
        return bmp
    }
}
