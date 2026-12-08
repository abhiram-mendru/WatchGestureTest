package com.abroom.gesturetest.wear

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.tasks.await
import org.json.JSONObject

/** Sends events to every connected phone over the Wearable Data Layer. */
class GestureSender(context: Context) {

    companion object {
        const val GESTURE_PATH = "/gesture"
        const val LEVEL_PATH = "/levels"
        private const val TAG = "GestureSender"
        private const val NODE_CACHE_MS = 10_000L
    }

    private val nodeClient = Wearable.getNodeClient(context)
    private val messageClient = Wearable.getMessageClient(context)

    private var cachedNodes: List<Node> = emptyList()
    private var cachedAtMs = 0L

    private suspend fun nodes(): List<Node> {
        val now = SystemClock.elapsedRealtime()
        if (cachedNodes.isEmpty() || now - cachedAtMs > NODE_CACHE_MS) {
            cachedNodes = nodeClient.connectedNodes.await()
            cachedAtMs = now
        }
        return cachedNodes
    }

    /** Detected motion gesture (twist, flick, swipe, double, circle, shake, punch/pull, unclear). */
    suspend fun send(result: GestureResult): Boolean = sendJson(
        GESTURE_PATH,
        JSONObject()
            .put("gesture", result.name)
            .put("kind", "motion")
            .put("axis", result.axis.toString())
            .put("sign", result.sign)
            .put("peak", result.peak.toDouble())
            .put("ratio", result.ratio.toDouble())
            .put("strokes", result.strokes)
            .put("durationMs", result.durationMs)
            .put("turnDeg", result.turnDeg.toDouble())
            .put("unit", result.unit),
    )

    /** Poses and mode changes (POSE_PALM_UP, ROLLER_ON, ...). */
    suspend fun sendEvent(name: String, kind: String): Boolean = sendJson(
        GESTURE_PATH,
        JSONObject().put("gesture", name).put("kind", kind),
    )

    /** Level 0-100, streamed while it changes. channel = "roller" (wrist roll/bezel) or "lift". */
    suspend fun sendLevel(
        level: Int,
        source: String,
        channel: String = "roller",
        rollDeg: Float? = null,     // roller: total wrist roll since roller mode started (unbounded)
        heightCm: Float? = null,    // lift: hand height change since lift mode started
    ): Boolean = sendJson(
        LEVEL_PATH,
        JSONObject().put("level", level).put("source", source).put("channel", channel).apply {
            rollDeg?.let { put("rollDeg", it.toDouble()) }
            heightCm?.let { put("heightCm", it.toDouble()) }
        },
    )

    /** @return true if the message was handed to at least one connected device. */
    private suspend fun sendJson(path: String, json: JSONObject): Boolean {
        return try {
            val targets = nodes()
            if (targets.isEmpty()) {
                Log.w(TAG, "No connected phone")
                return false
            }
            val payload = json.put("sentAt", System.currentTimeMillis())
                .toString()
                .toByteArray(Charsets.UTF_8)
            for (node in targets) {
                messageClient.sendMessage(node.id, path, payload).await()
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Send failed on $path", e)
            cachedNodes = emptyList()   // force a fresh node lookup next time
            false
        }
    }
}
