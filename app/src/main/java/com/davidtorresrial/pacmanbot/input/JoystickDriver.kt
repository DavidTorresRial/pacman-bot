package com.davidtorresrial.pacmanbot.input

import android.util.Log
import com.davidtorresrial.pacmanbot.core.MazeFrame
import com.davidtorresrial.pacmanbot.core.Move

/**
 * Translates AI moves into D-pad presses, and decides WHEN a press is actually needed.
 *
 * Sending a gesture every frame would flood the game; sending only on direction changes
 * loses presses the game drops. The rules:
 *  - a press is sent when the direction changes, when a tap must become a hold, or when
 *    the player has not changed cell for 0.7 s (the press was lost: repeat it);
 *  - after 1.5 s stuck in the same cell, taps are escalated to holds;
 *  - [Move.NONE] keeps the last direction; the pad is only released after 2 s idle.
 *
 * @param realWidth physical screen width, including system bars (gesture coordinates).
 * @param onPress called for every press that is really sent, for the calibration log.
 */
class JoystickDriver(
    private val realWidth: Int,
    private val realHeight: Int,
    private val onPress: (move: Move, hold: Boolean) -> Unit
) {
    // D-pad geometry, MEASURED on a real capture (not estimated): a circle centred at
    // (179.5, 658.5) with radius 44.5 px on a 360x732 capture, i.e. centre (0.4986, 0.8996).
    // Each arrow is pressed ~33 px from the centre, well inside the control.
    private val cx get() = realWidth * 0.4986f
    private val cy get() = realHeight * 0.8996f
    private val reachX get() = realWidth * 0.090f
    private val reachY get() = realHeight * 0.045f

    private var lastRealMoveAt = 0L
    private var lastSentMove = Move.NONE
    private var lastSentHold = false
    private var lastCellSeen = -1
    private var lastPressAt = 0L
    private var lastMovedAt = 0L

    private var menuFrames = 0
    private var lastRestartTap = 0L

    fun drive(move: Move, holdTurn: Boolean, frame: MazeFrame) {
        menuFrames = 0
        val service = PacmanAccessibilityService.instance
        if (service == null) {
            Log.w(TAG, "Accessibility service not connected: detecting but cannot press. " +
                "Enable it in Settings > Accessibility > PacmanBot.")
            return
        }

        val now = System.currentTimeMillis()
        if (move == Move.NONE) {
            if (now - lastRealMoveAt > 2000L && lastSentMove != Move.NONE) {
                service.releaseJoystick()
                onPress(Move.NONE, false)
                lastSentMove = Move.NONE
            }
            return
        }
        lastRealMoveAt = now

        // Movement is measured in CELLS: pixel jitter made the bot believe it was moving
        // when a press had been lost, so the retry never fired.
        val cellNow = frame.playerCell
        if (cellNow != lastCellSeen) { lastCellSeen = cellNow; lastMovedAt = now }
        if (lastMovedAt == 0L) lastMovedAt = now

        val stuck = now - lastMovedAt > 1500L
        val hold = holdTurn || stuck
        val repeat = now - lastPressAt > 700L && now - lastMovedAt > 700L
        if (move == lastSentMove && hold == lastSentHold && !repeat) return
        lastSentMove = move
        lastSentHold = hold
        lastPressAt = now

        onPress(move, hold)
        press(service, move, hold)
    }

    /**
     * Executes an action byte from the PC brain:
     * `0` release, `1..4` tap U/D/L/R, `5..8` hold U/D/L/R, `9` tap "play again".
     */
    fun execute(action: Int) {
        val service = PacmanAccessibilityService.instance ?: return
        when (action) {
            0 -> service.releaseJoystick()
            in 1..4 -> press(service, MOVES[action - 1], hold = false)
            in 5..8 -> press(service, MOVES[action - 5], hold = true)
            9 -> { service.releaseJoystick(); tapPlayAgain(service) }
        }
    }

    /**
     * Game-over screen: release the pad and, once the menu has been seen for ~0.5 s, tap
     * "play again" (at 50% / 75% of the physical screen) to start a new round unattended.
     */
    fun onMenu() {
        val service = PacmanAccessibilityService.instance ?: return
        service.releaseJoystick()
        lastSentMove = Move.NONE
        lastSentHold = false
        menuFrames++
        val now = System.currentTimeMillis()
        if (menuFrames >= 15 && now - lastRestartTap > 4000L) {
            lastRestartTap = now
            tapPlayAgain(service)
            Log.d(TAG, "Game over detected: tapping 'play again'")
        }
    }

    private fun tapPlayAgain(service: PacmanAccessibilityService) =
        service.tap(realWidth * 0.50f, realHeight * 0.75f)

    private fun press(service: PacmanAccessibilityService, move: Move, hold: Boolean) {
        when (move) {
            Move.UP -> service.pushJoystick(cx, cy - reachY, hold)
            Move.DOWN -> service.pushJoystick(cx, cy + reachY, hold)
            Move.LEFT -> service.pushJoystick(cx - reachX, cy, hold)
            Move.RIGHT -> service.pushJoystick(cx + reachX, cy, hold)
            Move.NONE -> {}
        }
    }

    private companion object {
        const val TAG = "PacmanBot"
        val MOVES = arrayOf(Move.UP, Move.DOWN, Move.LEFT, Move.RIGHT)
    }
}
