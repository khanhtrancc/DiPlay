package com.shilapi.xcertplay.relay

import com.shilapi.relay.SessionMessage
import com.shilapi.relay.SessionMessage.KeyAction
import com.shilapi.xcertplay.airplay.AirPlayContact
import com.shilapi.xcertplay.airplay.AirPlayKnobState
import com.shilapi.xcertplay.airplay.CarPlayMediaButton

/**
 * The head unit's touches and semantic keys (docs/PHONE_RELAY.md, 3.9) to CarPlay, through the
 * controller's public input calls. [target] is null while no CarPlay session runs; input is then dropped.
 */
internal class RelayInputRouter(
    private val target: () -> Target?,
    private val videoWidth: Int,
    private val videoHeight: Int,
) {
    /** What the router drives: the parts of [com.shilapi.xcertplay.orchestration.CarPlayController] it uses. */
    interface Target {
        fun sendTouch(contacts: List<AirPlayContact>): Boolean
        fun sendMediaButton(index: Int): Boolean
        fun sendKnob(state: AirPlayKnobState): Boolean
        fun requestSiri(): Boolean
        fun answerCall(): Boolean
        fun endCall(): Boolean
    }

    fun touch(message: SessionMessage.Touch): Boolean {
        val target = target() ?: return false
        val contacts = message.contacts.map {
            AirPlayContact(
                id = it.id,
                x = normalized(it.x, videoWidth),
                y = normalized(it.y, videoHeight),
                down = it.down,
            )
        }
        return target.sendTouch(contacts)
    }

    /** Acts on the press; a release only matters for keys that are held, which CarPlay has none of here. */
    fun key(message: SessionMessage.Key): Boolean {
        if (!message.down) return true
        val target = target() ?: return false
        return when (message.action) {
            KeyAction.PLAY_PAUSE -> target.sendMediaButton(CarPlayMediaButton.PLAY_PAUSE)
            KeyAction.PLAY -> target.sendMediaButton(CarPlayMediaButton.PLAY)
            KeyAction.PAUSE -> target.sendMediaButton(CarPlayMediaButton.PAUSE)
            KeyAction.NEXT -> target.sendMediaButton(CarPlayMediaButton.NEXT)
            KeyAction.PREVIOUS -> target.sendMediaButton(CarPlayMediaButton.PREVIOUS)
            KeyAction.VOICE -> target.requestSiri()
            KeyAction.ANSWER -> target.answerCall()
            KeyAction.HANG_UP -> target.endCall()
            KeyAction.KNOB_ROTATE_LEFT -> target.sendKnob(AirPlayKnobState(wheel = -1))
            KeyAction.KNOB_ROTATE_RIGHT -> target.sendKnob(AirPlayKnobState(wheel = 1))
            KeyAction.KNOB_SELECT -> target.sendKnob(AirPlayKnobState(select = true))
            KeyAction.KNOB_BACK -> target.sendKnob(AirPlayKnobState(back = true))
            KeyAction.KNOB_UP -> target.sendKnob(AirPlayKnobState(y = -1))
            KeyAction.KNOB_DOWN -> target.sendKnob(AirPlayKnobState(y = 1))
            KeyAction.KNOB_LEFT -> target.sendKnob(AirPlayKnobState(x = -1))
            KeyAction.KNOB_RIGHT -> target.sendKnob(AirPlayKnobState(x = 1))
            KeyAction.HOME -> target.sendKnob(AirPlayKnobState(home = true))
            // CarPlay has no such key.
            KeyAction.RECENTS -> true
        }
    }

    private fun normalized(value: Int, size: Int): Double =
        if (size <= 1) 0.0 else (value.toDouble() / (size - 1)).coerceIn(0.0, 1.0)
}
