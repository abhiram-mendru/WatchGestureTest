package com.abroom.gesturetest.mobile

import android.util.Log
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import org.json.JSONObject
import java.util.Locale

/**
 * Receives messages from the watch, logs them, and drives the LIFX bulb selection:
 *   CIRCLE_CW = next bulb, CIRCLE_CCW = previous bulb, SHAKE (watch app closing) = release.
 *
 *  /gesture : motion gestures, poses, and mode changes (DIMMER_ON / DIMMER_OFF)
 *  /dimmer  : 0-100 levels streamed while they change; channel "dimmer" (wrist roll/bezel) or "lift"
 */
class GestureListenerService : WearableListenerService() {

    companion object {
        private const val TAG = "GestureTest"
        private const val GESTURE_PATH = "/gesture"
        private const val DIMMER_PATH = "/dimmer"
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
            DIMMER_PATH -> {
                val level = json.optInt("level", -1)
                if (level >= 0) {
                    GestureLog.setDimmerLevel(
                        level, json.optString("source", "?"), now, json.optString("channel", "dimmer"),
                    )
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
            "DIMMER_ON" -> GestureLog.setDimmerActive(true)
            "DIMMER_OFF" -> GestureLog.setDimmerActive(false)
            "LIFT_ON" -> GestureLog.setDimmerActive(true, channel = "lift")
            "LIFT_OFF" -> GestureLog.setDimmerActive(false, channel = "lift")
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
