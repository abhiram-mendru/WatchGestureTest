package com.abroom.gesturetest.mobile

import android.util.Log
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import org.json.JSONObject
import java.util.Locale

/**
 * Receives gesture messages from the watch. It only logs them; it does not act on them.
 * This is where light control (LIFX, Govee, etc.) would go later.
 */
class GestureListenerService : WearableListenerService() {

    companion object {
        private const val TAG = "GestureTest"
        private const val PATH = "/gesture"
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        if (messageEvent.path != PATH) return

        val now = System.currentTimeMillis()
        val raw = String(messageEvent.data, Charsets.UTF_8)

        val entry = try {
            val json = JSONObject(raw)
            val gesture = json.optString("gesture", "UNKNOWN")
            val sign = json.optInt("sign", 0)
            val signChar = if (sign >= 0) "+" else "−"
            val details = String.format(
                Locale.US,
                "axis %s%s · peak %.1f rad/s · ratio %.1f · reversals %d · %d ms",
                json.optString("axis", "?"),
                signChar,
                json.optDouble("peak", 0.0),
                json.optDouble("ratio", 0.0),
                json.optInt("reversals", 0),
                json.optLong("durationMs", 0L),
            )
            val sentAt = json.optLong("sentAt", 0L)
            // Watch and phone clocks are network-synced, so this is only approximate.
            val latency = if (sentAt > 0) (now - sentAt).coerceAtLeast(0L) else null
            GestureEntry(now, gesture, details, latency)
        } catch (e: Exception) {
            GestureEntry(now, "UNPARSEABLE", raw, null)
        }

        Log.i(TAG, "${entry.gesture} | ${entry.details}")
        GestureLog.add(entry)
    }
}
