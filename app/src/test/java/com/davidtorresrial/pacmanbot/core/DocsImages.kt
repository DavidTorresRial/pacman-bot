package com.davidtorresrial.pacmanbot.core

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.util.ArrayDeque
import javax.imageio.ImageIO

/**
 * Regenerates the README images from the real pipeline running on real captures:
 *
 *     ./gradlew testDebugUnitTest -Pdocs --tests "*DocsImages*"
 *
 * Skipped in normal test runs.
 */
class DocsImages {

    private val out = File(System.getProperty("docs.out") ?: "docs")
    private val z = 2   // zoom
    // Board area of the capture, with a small margin.
    private val cropX = 30; private val cropY = 178; private val cropW = 300; private val cropH = 376

    private val bg = Color(0x0f, 0x0f, 0x0e)
    private val fg = Color(0xe6, 0xe4, 0xdc)
    private val muted = Color(0xa1, 0x9f, 0x95)
    private val accent = Color(0xe3, 0xb3, 0x41)

    private class Analysed(val img: BufferedImage, val f: MazeFrame, val ai: PacmanAI, val move: Move)

    private fun analyse(name: String): Analysed {
        val raw = Frames.load(name)
        val f = Frames.settle(MazeVision(), raw)
        val ai = PacmanAI()
        var move = Move.NONE
        repeat(4) { move = ai.solve(f) }
        val img = BufferedImage(raw.w, raw.h, BufferedImage.TYPE_INT_RGB)
        img.setRGB(0, 0, raw.w, raw.h, raw.pixels, 0, raw.w)
        return Analysed(img, f, ai, move)
    }

    @Test
    fun render() {
        assumeTrue(System.getProperty("docs.render") == "true")
        out.mkdirs()
        renderPipeline(analyse("shot_6.png"))
        renderStates()
    }

    // ---------------------------------------------------------------- pipeline

    private fun renderPipeline(a: Analysed) {
        val pw = cropW * z; val ph = cropH * z
        val gap = 28; val top = 64; val bottom = 20
        val canvas = BufferedImage(pw * 3 + gap * 4, ph + top + bottom, BufferedImage.TYPE_INT_RGB)
        val g = canvas.graphics2D()
        g.color = bg; g.fillRect(0, 0, canvas.width, canvas.height)

        val titles = listOf(
            "1. Screen capture (360x732)" to "MediaProjection, half resolution",
            "2. What the bot sees" to "15x19 grid: walls, food, power-ups, sprites",
            "3. What the bot plans" to "Distance field, ghost danger zone, route"
        )
        for (i in 0..2) {
            val x = gap + i * (pw + gap)
            g.color = fg; g.font = Font("SansSerif", Font.BOLD, 20); g.drawString(titles[i].first, x, 30)
            g.color = muted; g.font = Font("SansSerif", Font.PLAIN, 15); g.drawString(titles[i].second, x, 52)
            val panel = when (i) { 0 -> screen(a); 1 -> seen(a); else -> planned(a) }
            g.drawImage(panel, x, top, null)
        }
        g.dispose()
        ImageIO.write(canvas, "png", File(out, "pipeline.png"))
    }

    /** Cropped, zoomed screenshot. */
    private fun screen(a: Analysed): BufferedImage {
        val p = BufferedImage(cropW * z, cropH * z, BufferedImage.TYPE_INT_RGB)
        val g = p.graphics2D()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR)
        g.drawImage(a.img.getSubimage(cropX, cropY, cropW, cropH), 0, 0, cropW * z, cropH * z, null)
        g.dispose()
        return p
    }

    private fun cellRect(f: MazeFrame, c: Int, r: Int): IntArray {
        val x = ((f.originX + c * f.cellW - cropX) * z).toInt()
        val y = ((f.originY + r * f.cellH - cropY) * z).toInt()
        return intArrayOf(x, y, (f.cellW * z).toInt(), (f.cellH * z).toInt())
    }

    /** Vision overlay on the screenshot, like DebugRenderer.overlay on the phone. */
    private fun seen(a: Analysed): BufferedImage {
        val p = screen(a)
        val g = p.graphics2D()
        val f = a.f
        for (r in 0 until f.rows) for (c in 0 until f.cols) {
            val (x, y, w, h) = cellRect(f, c, r).toList()
            when (f.cell[f.index(c, r)]) {
                Cell.WALL -> { g.color = Color(255, 140, 0, 110); g.fillRect(x, y, w, h) }
                Cell.FOOD -> { g.color = Color(255, 70, 70); g.fillOval(x + w / 2 - 5, y + h / 2 - 5, 10, 10) }
                Cell.POWER -> { g.color = Color(255, 0, 220); g.fillOval(x + w / 2 - 11, y + h / 2 - 11, 22, 22) }
            }
        }
        g.color = Color(220, 220, 220, 60); g.stroke = BasicStroke(1f)
        for (c in 0..f.cols) { val x = cellRect(f, c, 0)[0]; g.drawLine(x, cellRect(f, 0, 0)[1], x, cellRect(f, 0, f.rows)[1]) }
        for (r in 0..f.rows) { val y = cellRect(f, 0, r)[1]; g.drawLine(cellRect(f, 0, 0)[0], y, cellRect(f, f.cols, 0)[0], y) }
        sprites(g, f)
        g.dispose()
        return p
    }

    /** Logical map with the planning data: BFS distance, ghost danger, goal and route. */
    private fun planned(a: Analysed): BufferedImage {
        val f = a.f
        val p = BufferedImage(cropW * z, cropH * z, BufferedImage.TYPE_INT_RGB)
        val g = p.graphics2D()
        g.color = Color(8, 8, 8); g.fillRect(0, 0, p.width, p.height)
        val dist = bfs(f, f.playerCell)
        val ghost = if (f.ghostCol >= 0 && !f.ghostEdible) bfs(f, f.ghostCell) else null
        val maxD = dist.maxOrNull()?.coerceAtLeast(1) ?: 1
        for (r in 0 until f.rows) for (c in 0 until f.cols) {
            val i = f.index(c, r)
            val (x, y, w, h) = cellRect(f, c, r).toList()
            if (f.cell[i] == Cell.WALL) { g.color = Color(0x3a, 0x2f, 0x12); g.fillRect(x, y, w, h); continue }
            // Corridor shaded by distance from the player (near = bright).
            val t = if (dist[i] < 0) 0f else 1f - dist[i].toFloat() / maxD
            g.color = Color((20 + 40 * t).toInt(), (40 + 110 * t).toInt(), (60 + 150 * t).toInt())
            g.fillRect(x + 1, y + 1, w - 2, h - 2)
            // Ghost danger zone: the cells the router makes expensive (radius 6).
            val gd = ghost?.get(i) ?: -1
            if (gd in 0 until 6) { g.color = Color(255, 60, 60, 40 + (6 - gd) * 22); g.fillRect(x + 1, y + 1, w - 2, h - 2) }
            if (f.cell[i] == Cell.FOOD) { g.color = Color(255, 230, 230, 180); g.fillOval(x + w / 2 - 3, y + h / 2 - 3, 6, 6) }
            if (f.cell[i] == Cell.POWER) { g.color = Color(255, 0, 220); g.fillOval(x + w / 2 - 9, y + h / 2 - 9, 18, 18) }
        }
        // Route and goal.
        val path = a.ai.path
        g.color = Color(0, 230, 255); g.stroke = BasicStroke(7f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        for (k in 1 until path.size) {
            val (x1, y1) = center(f, path[k - 1]); val (x2, y2) = center(f, path[k])
            g.drawLine(x1, y1, x2, y2)
        }
        if (a.ai.dbgTarget >= 0) {
            val (x, y, w, h) = cellRect(f, a.ai.dbgTarget % f.cols, a.ai.dbgTarget / f.cols).toList()
            g.color = Color.YELLOW; g.stroke = BasicStroke(4f)
            g.drawLine(x + 6, y + 6, x + w - 6, y + h - 6); g.drawLine(x + w - 6, y + 6, x + 6, y + h - 6)
        }
        sprites(g, f)
        // Decision badge.
        g.font = Font("Monospaced", Font.BOLD, 18)
        val label = "mode ${a.ai.dbgMode}  ->  ${a.move}"
        g.color = Color(0, 0, 0, 200); g.fillRect(0, p.height - 34, p.width, 34)
        g.color = accent; g.drawString(label, 12, p.height - 11)
        g.dispose()
        return p
    }

    // ---------------------------------------------------------------- states

    /** The three situations the vision must tell apart, each with its decision. */
    private fun renderStates() {
        val shots = listOf(
            Triple("shot_3.png", "Round intro", "Maze dimmed, no food: not learned, bot waits"),
            Triple("shot_4.png", "Playing", "Map settled: sweep the maze"),
            Triple("shot_13.png", "Power-up eaten", "Ghost shows only its eyes: hunt it")
        )
        val pw = cropW * z; val ph = cropH * z
        val gap = 28; val top = 64; val bottom = 20
        val canvas = BufferedImage(pw * shots.size + gap * (shots.size + 1), ph + top + bottom, BufferedImage.TYPE_INT_RGB)
        val g = canvas.graphics2D()
        g.color = bg; g.fillRect(0, 0, canvas.width, canvas.height)
        shots.forEachIndexed { k, (file, title, sub) ->
            val a = analyse(file)
            val x = gap + k * (pw + gap)
            g.color = fg; g.font = Font("SansSerif", Font.BOLD, 20); g.drawString(title, x, 30)
            g.color = muted; g.font = Font("SansSerif", Font.PLAIN, 15); g.drawString(sub, x, 52)
            val panel = if (!a.f.mapReady) screen(a) else seen(a)
            val pg = panel.graphics2D()
            val state = when {
                a.f.menu -> "MENU"
                !a.f.mapReady -> "MAPPING (food ${a.f.foodCount})"
                else -> "${a.ai.dbgMode}  ->  ${a.move}"
            }
            pg.font = Font("Monospaced", Font.BOLD, 18)
            pg.color = Color(0, 0, 0, 200); pg.fillRect(0, panel.height - 34, panel.width, 34)
            pg.color = accent; pg.drawString(state, 12, panel.height - 11)
            pg.dispose()
            g.drawImage(panel, x, top, null)
        }
        g.dispose()
        ImageIO.write(canvas, "png", File(out, "states.png"))
    }

    // ---------------------------------------------------------------- helpers

    private fun sprites(g: Graphics2D, f: MazeFrame) {
        g.stroke = BasicStroke(5f)
        if (f.playerCol >= 0) {
            val (x, y, w, h) = cellRect(f, f.playerCol, f.playerRow).toList()
            g.color = Color(60, 255, 60); g.drawRect(x, y, w, h)
        }
        if (f.ghostCol >= 0) {
            val (x, y, w, h) = cellRect(f, f.ghostCol, f.ghostRow).toList()
            g.color = if (f.ghostEdible) Color.WHITE else Color(60, 160, 255); g.drawRect(x, y, w, h)
        }
    }

    private fun center(f: MazeFrame, i: Int): Pair<Int, Int> {
        val (x, y, w, h) = cellRect(f, i % f.cols, i / f.cols).toList()
        return Pair(x + w / 2, y + h / 2)
    }

    private fun bfs(f: MazeFrame, start: Int): IntArray {
        val d = IntArray(f.cell.size) { -1 }
        d[start] = 0
        val q = ArrayDeque<Int>().apply { add(start) }
        while (q.isNotEmpty()) {
            val cur = q.poll()
            val c = cur % f.cols; val r = cur / f.cols
            for ((dc, dr) in listOf(0 to -1, 0 to 1, -1 to 0, 1 to 0)) {
                val nc = c + dc; val nr = r + dr
                if (nc !in 0 until f.cols || nr !in 0 until f.rows) continue
                val ni = f.index(nc, nr)
                if (d[ni] >= 0 || f.cell[ni] == Cell.WALL) continue
                d[ni] = d[cur] + 1; q.add(ni)
            }
        }
        return d
    }

    private fun BufferedImage.graphics2D(): Graphics2D = (graphics as Graphics2D).apply {
        setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
    }
}
