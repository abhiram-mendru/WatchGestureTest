package com.abroom.gesturetest.mobile

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** One LIFX bulb as returned by GET /v1/lights. */
data class LifxLight(
    val id: String,
    val label: String,
    val group: String,
    val connected: Boolean,
    val power: String,        // "on" / "off"
    val brightness: Double,   // 0.0 - 1.0
    val hue: Double,          // 0 - 360
    val saturation: Double,   // 0.0 - 1.0
    val kelvin: Int,
    val hasColor: Boolean = true,
    val minKelvin: Int = 2500,
    val maxKelvin: Int = 9000,
)

class LifxException(val code: Int, message: String) : Exception(message)

/**
 * Minimal client for the LIFX cloud HTTP API (https://api.lifx.com/v1).
 * Rate limit: 120 requests per 60 s per token. All calls run on Dispatchers.IO.
 */
class LifxClient(private val token: String) {

    companion object {
        private const val BASE = "https://api.lifx.com/v1"
        private const val TIMEOUT_MS = 8_000
    }

    /** All bulbs on the account (selector "all"), or the ones matching [selector]. */
    suspend fun listLights(selector: String = "all"): List<LifxLight> {
        val body = request("GET", "/lights/${enc(selector)}", null)
        val arr = JSONArray(body)
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val color = o.optJSONObject("color") ?: JSONObject()
            val caps = o.optJSONObject("product")?.optJSONObject("capabilities") ?: JSONObject()
            LifxLight(
                id = o.getString("id"),
                label = o.optString("label", o.getString("id")),
                group = o.optJSONObject("group")?.optString("name", "") ?: "",
                connected = o.optBoolean("connected", false),
                power = o.optString("power", "off"),
                brightness = o.optDouble("brightness", 1.0),
                hue = color.optDouble("hue", 0.0),
                saturation = color.optDouble("saturation", 0.0),
                kelvin = color.optInt("kelvin", 3500),
                hasColor = caps.optBoolean("has_color", true),
                minKelvin = caps.optInt("min_kelvin", 2500),
                maxKelvin = caps.optInt("max_kelvin", 9000),
            )
        }
    }

    /** PUT /lights/{selector}/state with the given fields (power, color, brightness, duration...). */
    suspend fun setState(selector: String, state: JSONObject) {
        request("PUT", "/lights/${enc(selector)}/state", state)
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private suspend fun request(method: String, path: String, json: JSONObject?): String =
        withContext(Dispatchers.IO) {
            if (token.isBlank()) throw LifxException(0, "No LIFX token. Add lifx.token to local.properties and rebuild.")
            val conn = URL(BASE + path).openConnection() as HttpURLConnection
            try {
                conn.requestMethod = method
                conn.connectTimeout = TIMEOUT_MS
                conn.readTimeout = TIMEOUT_MS
                conn.setRequestProperty("Authorization", "Bearer $token")
                conn.setRequestProperty("Accept", "application/json")
                if (json != null) {
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.outputStream.use { it.write(json.toString().toByteArray(Charsets.UTF_8)) }
                }
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
                if (code !in 200..299) {
                    val reason = when (code) {
                        401 -> "LIFX token rejected (401). Check lifx.token."
                        404 -> "No LIFX bulb matched (404)."
                        429 -> "LIFX rate limit hit (429). Wait a minute."
                        else -> "LIFX error $code"
                    }
                    throw LifxException(code, reason)
                }
                text
            } finally {
                conn.disconnect()
            }
        }
}
