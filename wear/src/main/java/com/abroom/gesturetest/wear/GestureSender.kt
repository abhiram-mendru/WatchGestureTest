package com.abroom.gesturetest.wear

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.tasks.await
import org.json.JSONObject

/** Sends a detected gesture to every connected phone over the Wearable Data Layer. */
class GestureSender(context: Context) {

    companion object {
        const val PATH = "/gesture"
        private const val TAG = "GestureSender"
    }

    private val nodeClient = Wearable.getNodeClient(context)
    private val messageClient = Wearable.getMessageClient(context)

    /** @return true if the message was handed to at least one connected device. */
    suspend fun send(result: GestureResult): Boolean {
        return try {
            val nodes = nodeClient.connectedNodes.await()
            if (nodes.isEmpty()) {
                Log.w(TAG, "No connected phone")
                return false
            }
            val payload = JSONObject()
                .put("gesture", result.name)
                .put("axis", result.axis.toString())
                .put("sign", result.sign)
                .put("peak", result.peak.toDouble())
                .put("ratio", result.ratio.toDouble())
                .put("reversals", result.reversals)
                .put("durationMs", result.durationMs)
                .put("sentAt", System.currentTimeMillis())
                .toString()
                .toByteArray(Charsets.UTF_8)

            for (node in nodes) {
                messageClient.sendMessage(node.id, PATH, payload).await()
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Send failed", e)
            false
        }
    }
}
