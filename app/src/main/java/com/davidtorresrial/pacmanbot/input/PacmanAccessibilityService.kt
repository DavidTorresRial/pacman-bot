package com.davidtorresrial.pacmanbot.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent

/**
 * Injects touches into the game through the Accessibility gesture API.
 *
 * The on-screen control is a 4-button D-pad. Pressing a direction is modelled as ONE
 * continuous, self-perpetuating gesture: a short stroke that keeps being continued
 * (`continueStroke`) while the button must stay pressed, so there are never two gestures
 * fighting each other. Changing direction lifts the finger first, because sliding from one
 * button onto another is not a press of the second one.
 */
class PacmanAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    // Where the finger should be, in real screen coordinates.
    @Volatile private var desiredX = 0f
    @Volatile private var desiredY = 0f
    @Volatile private var wantActive = false

    // State of the continuous gesture.
    private var heldStroke: GestureDescription.StrokeDescription? = null
    private var heldX = 0f
    private var heldY = 0f
    // Exact point where the last stroke ended: a continuation must start there.
    private var endX = 0f
    private var endY = 0f
    private var pumping = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.d(TAG, "Accessibility service connected")
        instance = this
    }

    override fun onDestroy() {
        super.onDestroy()
        wantActive = false
        instance = null
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    /**
     * Presses the D-pad button at (tx, ty).
     *  - `hold = false`: a TAP. Press for [FLICK_MS] and release; used to go straight.
     *  - `hold = true`: keep the button pressed until [releaseJoystick]; used for turns, so
     *    the game takes the turn the moment the player lines up with the opening.
     * If a press is already active, only the target is updated.
     */
    fun pushJoystick(tx: Float, ty: Float, hold: Boolean) {
        desiredX = tx; desiredY = ty; wantActive = true
        mainHandler.removeCallbacks(autoRelease)
        mainHandler.post { if (!pumping) { pumping = true; startPump() } }
        if (!hold) mainHandler.postDelayed(autoRelease, FLICK_MS)
    }

    private val autoRelease = Runnable { wantActive = false }

    /** Lifts the finger on the next cycle. */
    fun releaseJoystick() {
        mainHandler.removeCallbacks(autoRelease)
        wantActive = false
    }

    private fun startPump() {
        // Press directly ON the arrow. Starting at the pad centre would first press the
        // centre button, which the game does not read as a direction. The stroke is 2 px
        // long because a zero-length path can be rejected.
        val p = Path().apply { moveTo(desiredX, desiredY); lineTo(desiredX, desiredY + 2f) }
        val s = GestureDescription.StrokeDescription(p, 0L, SEG_MS, true)
        heldStroke = s; heldX = desiredX; heldY = desiredY
        endX = desiredX; endY = desiredY + 2f
        val ok = dispatchGesture(GestureDescription.Builder().addStroke(s).build(), onSegment, mainHandler)
        if (!ok) { Log.w(TAG, "dispatchGesture returned false"); pumping = false }
    }

    private val onSegment = object : GestureResultCallback() {
        override fun onCompleted(gd: GestureDescription?) { pump() }
        override fun onCancelled(gd: GestureDescription?) {
            heldStroke = null; pumping = false
            if (wantActive) { pumping = true; startPump() }
        }
    }

    // After lifting: if a press is still wanted (direction changed), start a clean new one.
    private val onRelease = object : GestureResultCallback() {
        override fun onCompleted(gd: GestureDescription?) { if (wantActive) startPump() else pumping = false }
        override fun onCancelled(gd: GestureDescription?) { if (wantActive) startPump() else pumping = false }
    }

    private fun pump() {
        val prev = heldStroke
        if (prev == null) { pumping = false; return }
        val changed = heldX != desiredX || heldY != desiredY
        if (!wantActive || changed) {
            // Lift the finger: the order ended, or another button must be pressed.
            val p = Path().apply { moveTo(endX, endY); lineTo(endX, endY) }
            val end = prev.continueStroke(p, 0L, 30L, false)
            heldStroke = null
            dispatchGesture(GestureDescription.Builder().addStroke(end).build(), onRelease, mainHandler)
            return
        }
        // Keep the same button pressed (finger stays still on top of it).
        val p = Path().apply { moveTo(endX, endY); lineTo(endX, endY) }
        val next = prev.continueStroke(p, 0L, SEG_MS, true)
        heldStroke = next
        dispatchGesture(GestureDescription.Builder().addStroke(next).build(), onSegment, mainHandler)
    }

    /** Single tap, for menu buttons (e.g. "play again" on the game-over screen). */
    fun tap(x: Float, y: Float) {
        val p = Path().apply { moveTo(x, y) }
        val gd = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p, 0L, 60L))
            .build()
        dispatchGesture(gd, null, mainHandler)
    }

    companion object {
        private const val TAG = "PacmanBot"
        @Volatile var instance: PacmanAccessibilityService? = null
            private set
        /** Length of one segment of a held press. Short = fast reaction to changes. */
        private const val SEG_MS = 110L
        /** Duration of a tap. Longer than [SEG_MS] so the press is registered. */
        private const val FLICK_MS = 220L
    }
}
