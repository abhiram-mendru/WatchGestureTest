package com.abroom.gesturetest.mobile

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import org.json.JSONObject
import java.util.Locale

data class SelectorState(
    val lights: List<LifxLight> = emptyList(),   // selectable (online) bulbs, in order
    val index: Int = -1,                          // -1 = nothing selected
    val busy: Boolean = false,
    val message: String = "",
    val error: String? = null,
    val releaseAtMs: Long = 0L,
) {
    val selected: LifxLight? get() = lights.getOrNull(index)
}

/**
 * Cycles a "selection" through your LIFX bulbs:
 *  - next()/previous() (circle CW / CCW): put the current bulb back the way it was, move to the
 *    next/previous online bulb (sorted by group, then name, wrapping around), save its exact
 *    state, then turn it GREEN at its own brightness (turning it on if it was off).
 *  - release() (SHAKE, the Release button, or 30 s with no circles): put the selected bulb back.
 *
 * Saved states are kept in SharedPreferences, so a bulb can't get stuck green if Android closes
 * the app in between; anything still pending is restored on the next action or app start.
 * All LIFX calls run one at a time (each step = 1 restore + 1 read + 1 set = 3 requests).
 */
object BulbSelector {

    const val AUTO_RELEASE_MS = 30_000L
    private const val GREEN = "hue:120 saturation:1.0"
    private const val FADE_S = 0.3
    private const val MIN_BRIGHTNESS = 0.05      // if a bulb reports ~0 brightness, still make green visible
    private const val LIST_MAX_AGE_MS = 60_000L
    private const val PREFS = "bulb_selector"
    private const val KEY_PENDING = "pending"     // JSON {bulbId: savedState}
    private const val KEY_LAST_ACTION = "lastActionAt"
    private const val WATCH_PATH = "/selected"
    private const val TAG = "BulbSelector"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val client by lazy { LifxClient(BuildConfig.LIFX_TOKEN) }

    private val _state = MutableStateFlow(SelectorState())
    val state: StateFlow<SelectorState> = _state.asStateFlow()

    private var listFetchedAt = 0L
    private var releaseJob: Job? = null
    @Volatile private var initialized = false

    /** Call once with any context (safe to call repeatedly). Restores anything left over. */
    fun init(context: Context) {
        if (initialized) return
        initialized = true
        val app = context.applicationContext
        scope.launch {
            mutex.withLock {
                val last = prefs(app).getLong(KEY_LAST_ACTION, 0L)
                if (pending(app).length() == 0) return@withLock
                val remaining = last + AUTO_RELEASE_MS - System.currentTimeMillis()
                if (remaining <= 0) {
                    guarded("restore leftover") { restorePending(app) }
                } else {
                    scheduleAutoRelease(app, remaining)
                }
            }
        }
    }

    fun next(context: Context) = step(context.applicationContext, +1)
    fun previous(context: Context) = step(context.applicationContext, -1)

    fun release(context: Context, reason: String = "Released") {
        val app = context.applicationContext
        init(app)
        releaseJob?.cancel()
        scope.launch {
            mutex.withLock {
                guarded("release") {
                    restorePending(app)
                    _state.update { it.copy(index = -1, message = reason, releaseAtMs = 0L) }
                    notifyWatch(app, null, 0, 0)
                }
            }
        }
    }

    fun refresh(context: Context) {
        val app = context.applicationContext
        init(app)
        scope.launch { mutex.withLock { guarded("refresh") { ensureLights(force = true) } } }
    }

    // ---------------------------------------------------------------------------------------

    private fun step(app: Context, direction: Int) {
        init(app)
        scope.launch {
            mutex.withLock {
                guarded("select") {
                    ensureLights(force = false)
                    val lights = _state.value.lights
                    if (lights.isEmpty()) {
                        _state.update { it.copy(error = "No online LIFX bulbs found.") }
                        return@guarded
                    }

                    // 1) Put the currently selected bulb (and anything left over) back.
                    restorePending(app)

                    // 2) Move to the next/previous bulb, wrapping around.
                    val current = _state.value.index
                    val nextIndex = when {
                        current < 0 -> if (direction > 0) 0 else lights.size - 1
                        else -> Math.floorMod(current + direction, lights.size)
                    }
                    val target = lights[nextIndex]

                    // 3) Read its exact state right now, save it, then turn it green.
                    val fresh = client.listLights("id:${target.id}").firstOrNull() ?: target
                    savePending(app, fresh)
                    client.setState(
                        "id:${fresh.id}",
                        JSONObject()
                            .put("power", "on")
                            .put("color", GREEN)
                            .put("brightness", fresh.brightness.coerceAtLeast(MIN_BRIGHTNESS))
                            .put("duration", FADE_S),
                    )

                    val releaseAt = System.currentTimeMillis() + AUTO_RELEASE_MS
                    _state.update {
                        it.copy(index = nextIndex, message = "Selected ${fresh.label}", releaseAtMs = releaseAt)
                    }
                    notifyWatch(app, fresh.label, nextIndex + 1, lights.size)
                    scheduleAutoRelease(app, AUTO_RELEASE_MS)
                }
            }
        }
    }

    private fun scheduleAutoRelease(app: Context, delayMs: Long) {
        releaseJob?.cancel()
        releaseJob = scope.launch {
            delay(delayMs)
            release(app, "Auto-released after ${AUTO_RELEASE_MS / 1000} s")
        }
    }

    /** Fetch the online bulbs (sorted by group, then name) if we don't have a recent list. */
    private suspend fun ensureLights(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && _state.value.lights.isNotEmpty() && now - listFetchedAt < LIST_MAX_AGE_MS) return
        val selectedId = _state.value.selected?.id
        val lights = client.listLights("all")
            .filter { it.connected }
            .sortedWith(compareBy({ it.group.lowercase(Locale.US) }, { it.label.lowercase(Locale.US) }))
        listFetchedAt = now
        val newIndex = if (selectedId == null) -1 else lights.indexOfFirst { it.id == selectedId }
        _state.update { it.copy(lights = lights, index = newIndex) }
    }

    /** Put every saved bulb back exactly as it was; keeps any that fail so they can be retried. */
    private suspend fun restorePending(app: Context) {
        val pending = pending(app)
        val ids = pending.keys().asSequence().toList()
        for (id in ids) {
            val s = pending.getJSONObject(id)
            val color = String.format(
                Locale.US, "hue:%.2f saturation:%.4f kelvin:%d",
                s.getDouble("hue"), s.getDouble("saturation"), s.getInt("kelvin"),
            )
            client.setState(
                "id:$id",
                JSONObject()
                    .put("power", s.getString("power"))
                    .put("color", color)
                    .put("brightness", s.getDouble("brightness"))
                    .put("duration", FADE_S),
            )
            pending.remove(id)
            prefs(app).edit().putString(KEY_PENDING, pending.toString()).apply()
        }
    }

    private fun savePending(app: Context, light: LifxLight) {
        val pending = pending(app)
        pending.put(
            light.id,
            JSONObject()
                .put("label", light.label)
                .put("power", light.power)
                .put("brightness", light.brightness)
                .put("hue", light.hue)
                .put("saturation", light.saturation)
                .put("kelvin", light.kelvin),
        )
        prefs(app).edit()
            .putString(KEY_PENDING, pending.toString())
            .putLong(KEY_LAST_ACTION, System.currentTimeMillis())
            .apply()
    }

    /** Tell the watch which bulb is selected (label = null means nothing). */
    private suspend fun notifyWatch(app: Context, label: String?, position: Int, count: Int) {
        try {
            val payload = JSONObject()
                .put("label", label ?: "")
                .put("position", position)
                .put("count", count)
                .toString().toByteArray(Charsets.UTF_8)
            val nodes = Wearable.getNodeClient(app).connectedNodes.await()
            val messages = Wearable.getMessageClient(app)
            for (node in nodes) messages.sendMessage(node.id, WATCH_PATH, payload).await()
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't notify the watch", e)
        }
    }

    private suspend fun guarded(what: String, block: suspend () -> Unit) {
        _state.update { it.copy(busy = true, error = null) }
        try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, "$what failed", e)
            _state.update { it.copy(error = e.message ?: e.toString()) }
        } finally {
            _state.update { it.copy(busy = false) }
        }
    }

    private fun prefs(app: Context) = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun pending(app: Context) = JSONObject(prefs(app).getString(KEY_PENDING, "{}") ?: "{}")
}
