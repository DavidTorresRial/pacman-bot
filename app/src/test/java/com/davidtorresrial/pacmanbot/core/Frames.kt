package com.davidtorresrial.pacmanbot.core

import java.awt.image.BufferedImage
import javax.imageio.ImageIO

/** Real 360x732 captures from the phone, stored under src/test/resources/frames. */
object Frames {
    class Image(val pixels: IntArray, val w: Int, val h: Int)

    fun load(name: String): Image {
        val stream = Frames::class.java.getResourceAsStream("/frames/$name")
            ?: error("missing test frame $name")
        val img: BufferedImage = stream.use { ImageIO.read(it) }
        val w = img.width
        val h = img.height
        return Image(img.getRGB(0, 0, w, h, null, 0, w), w, h)
    }

    /** Feeds the same frame [times] times, as if the game were paused, and returns the last result. */
    fun settle(vision: MazeVision, img: Image, times: Int = 30): MazeFrame {
        var f: MazeFrame? = null
        repeat(times) { f = vision.analyze(img.pixels, img.w, img.h, 2f) }
        return f!!
    }

    fun ascii(f: MazeFrame): String = buildString {
        for (r in 0 until f.rows) {
            for (c in 0 until f.cols) {
                val i = f.index(c, r)
                append(
                    when {
                        i == f.playerCell -> 'P'
                        i == f.ghostCell -> if (f.ghostEdible) 'e' else 'G'
                        else -> when (f.cell[i]) { Cell.WALL -> '#'; Cell.FOOD -> '.'; Cell.POWER -> 'o'; else -> ' ' }
                    }
                )
            }
            append('\n')
        }
    }
}
