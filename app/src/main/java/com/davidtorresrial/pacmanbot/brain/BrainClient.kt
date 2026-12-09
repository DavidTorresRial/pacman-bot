package com.davidtorresrial.pacmanbot.brain

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Optional "remote brain": streams every frame to a Node.js process on the PC
 * (`webviewer/brain.js`) and gets the action back. The phone then only captures and
 * presses; vision and AI run on the PC, where they can be inspected live in a browser.
 *
 * Connection over USB, no Wi-Fi involved:
 * ```
 * adb reverse tcp:8091 tcp:8091     # the phone's localhost:8091 now reaches the PC
 * ```
 * Wire protocol, one round trip per frame:
 * ```
 * phone -> PC : [int32 len][int16 w][int16 h][RGB: w*h*3 bytes]
 * PC -> phone : [1 byte action]   0 release, 1-4 tap U/D/L/R, 5-8 hold U/D/L/R, 9 play again
 * ```
 * If the PC is not there, [sendFrame] returns -1 and the phone uses its local AI.
 */
class BrainClient(
    private val host: String = "127.0.0.1",
    private val port: Int = 8091
) {
    @Volatile
    var connected = false
        private set

    private var socket: Socket? = null
    private var out: DataOutputStream? = null
    private var inp: DataInputStream? = null
    private var rgb: ByteArray = ByteArray(0)
    private var lastTry = 0L

    /** Sends one ARGB frame and returns the PC's action (0..9), or -1 without a brain. */
    fun sendFrame(pixels: IntArray, w: Int, h: Int): Int {
        if (!ensureConnected()) return -1
        return try {
            val n = w * h
            val need = n * 3
            if (rgb.size != need) rgb = ByteArray(need)
            var j = 0
            for (i in 0 until n) {
                val p = pixels[i]
                rgb[j++] = ((p shr 16) and 0xFF).toByte()
                rgb[j++] = ((p shr 8) and 0xFF).toByte()
                rgb[j++] = (p and 0xFF).toByte()
            }
            val o = out!!
            o.writeInt(need + 4)   // payload length: w, h + RGB
            o.writeShort(w)
            o.writeShort(h)
            o.write(rgb)
            o.flush()
            inp!!.readUnsignedByte()
        } catch (e: Exception) {
            close()
            -1
        }
    }

    private fun ensureConnected(): Boolean {
        if (connected) return true
        val now = System.currentTimeMillis()
        if (now - lastTry < 1000L) return false   // do not retry on every frame
        lastTry = now
        return try {
            val s = Socket()
            s.connect(InetSocketAddress(host, port), 400)
            s.tcpNoDelay = true
            socket = s
            out = DataOutputStream(BufferedOutputStream(s.getOutputStream()))
            inp = DataInputStream(BufferedInputStream(s.getInputStream()))
            connected = true
            true
        } catch (e: Exception) {
            close()
            false
        }
    }

    fun close() {
        connected = false
        try { socket?.close() } catch (_: Exception) {}
        socket = null; out = null; inp = null
    }
}
