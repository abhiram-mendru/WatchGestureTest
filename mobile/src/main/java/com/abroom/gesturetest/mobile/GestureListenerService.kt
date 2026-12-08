package com.abroom.gesturetest.mobile

import android.util.Log
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import org.json.JSONObject
import java.util.Locale

/**
 * Receives messages from the watch, logs them, and drives the LIFX bulb selection:
 *   CIRCLE_CW = next bulb, CIRCLE_CCW = previous bulb, DOUBLE_TWIST_PALM_DOWN = all bulbs,
 *   SHAKE (watch app closing) = release,
 *   DOUBLE_FLICK_UP / DOWN = color / white mode, arm-raised roll = hue or warmth,
 *   palm-up lift = brightness (see BulbSelector).
 *
 *  /gesture : motion gestures, poses, and mode changes (ROLLER_ON / ROLLER_OFF, LIFT_ON / LIFT_OFF)
 *  /levels  : 0-100 levels streamed while they change; channel "roller" (wrist roll/bezel) or "lift"
 */
class GestureListenerService : WearableListenerService() {

    companion object {
        private const val TAG = "GestureTest"
        private const val GESTURE_PATH = "/gesture"
        private const val LEVEL_PATH = "/levels"
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        val now = System.currentTimeMillis()
        val raw = String(messageEvent.data, Charsets.UTF_8)
        val json = try {
            JSONObject(raw)
        } catch (e: Exception) {
            GestureLog.add(GestureEntry(now, "UNPARSEABLE", raw, null))
            return
        }

        when (messageEvent.path) {
            LEVEL_PATH -> {
                val level = json.optInt("level", -1)
                val channel = json.optString("channel", "roller")
                if (level >= 0) {
                    GestureLog.setLevel(level, json.optString("source", "?"), now, channel)
                }
                // Unbounded gesture amounts for the selected LIFX bulb.
                if (channel == "roller" && json.has("rollDeg")) {
                    BulbSelector.onRoll(applicationContext, json.getDouble("rollDeg"))
                }
                if (channel == "lift" && json.has("heightCm")) {
                    BulbSelector.onLift(applicationContext, json.getDouble("heightCm"))
                }
            }
            GESTURE_PATH -> handleGesture(json, now)
        }
    }

    private fun handleGesture(json: JSONObject, now: Long) {
        val gesture = json.optString("gesture", "UNKNOWN")
        val kind = json.optString("kind", "motion")

        when (gesture) {
            "CIRCLE_CW" -> BulbSelector.next(applicationContext)
            "CIRCLE_CCW" -> BulbSelector.previous(applicationContext)
            "SHAKE" -> BulbSelector.release(applicationContext, "Released (watch app closed)")
            "DOUBLE_TWIST_PALM_DOWN" -> BulbSelector.selectAll(applicationContext)
            "DOUBLE_FLICK_UP" -> BulbSelector.setMode(applicationContext, BulbMode.COLOR)
            "DOUBLE_FLICK_DOWN" -> BulbSelector.setMode(applicationContext, BulbMode.WHITE)
            "ROLLER_ON" -> { GestureLog.setModeActive(true); BulbSelector.resetRollAnchor() }
            "ROLLER_OFF" -> { GestureLog.setModeActive(false); BulbSelector.resetRollAnchor() }
            "LIFT_ON" -> { GestureLog.setModeActive(true, channel = "lift"); BulbSelector.resetLiftAnchor() }
            "MODE_AUTO_END" -> BulbSelector.flash(applicationContext)
            "LIFT_OFF" -> { GestureLog.setModeActive(false, channel = "lift"); BulbSelector.resetLiftAnchor() }
        }

        val details = when (kind) {
            "motion" -> {
                val signChar = if (json.optInt("sign", 0) >= 0) "+" else "−"
                val base = String.format(
                    Locale.US,
                    "axis %s%s · peak %.1f %s · ratio %.1f · strokes %d · %d ms",
                    json.optString("axis", "?"),
                    signChar,
                    json.optDouble("peak", 0.0),
                    json.optString("unit", "rad/s"),
                    json.optDouble("ratio", 0.0),
                    json.optInt("strokes", 0),
                    json.optLong("durationMs", 0L),
                )
                val turn = json.optDouble("turnDeg", 0.0)
                if (turn != 0.0) String.format(Locale.US, "%s · turn %.0f°", base, turn) else base
            }
            "pose" -> "held pose"
            "mode" -> "mode change"
            else -> kind
        }

        val sentAt = json.optLong("sentAt", 0L)
        // Watch and phone clocks are network-synced, so this is only approximate.
        val latency = if (sentAt > 0) (now - sentAt).coerceAtLeast(0L) else null
        val entry = GestureEntry(now, gesture, details, latency)

        Log.i(TAG, "$gesture | $details")
        GestureLog.add(entry)
    }
}
