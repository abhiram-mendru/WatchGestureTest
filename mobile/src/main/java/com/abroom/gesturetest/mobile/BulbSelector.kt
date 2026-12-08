package com.abroom.gesturetest.mobile

import android.content.Context
import android.os.SystemClock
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

enum class BulbMode { COLOR, WHITE }

/** Live state of the selected bulb. */
data class Focus(
    val id: String,
    val label: String,
    val mode: BulbMode,
    val hue: Double,            // 0-360
    val saturation: Double,     // used in COLOR mode (WHITE mode sends 0)
    val kelvin: Int,
    val brightness: Double,     // 0-1
    val hasColor: Boolean,
    val minKelvin: Int,
    val maxKelvin: Int,
    val adjusted: Boolean,      // once changed, the bulb keeps its new look when you move on
    val members: List<String> = emptyList(),   // "all lights": every bulb id; empty = just `id`
    val memberBrightness: Map<String, Double> = emptyMap(),   // "all lights": each bulb's own level
) {
    /** Bulb ids this focus controls. */
    val ids: List<String> get() = members.ifEmpty { listOf(id) }
    val isAll: Boolean get() = members.size > 1
}

data class SelectorState(
    val lights: List<LifxLight> = emptyList(),   // selectable (online) bulbs, in order
    val index: Int = -1,                          // -1 = nothing selected
    val focus: Focus? = null,
    val busy: Boolean = false,
    val message: String = "",
    val error: String? = null,
    val releaseAtMs: Long = 0L,
    val link: String = "",                        // "LAN" / "cloud" for live adjustments
) {
    val selected: LifxLight? get() = lights.getOrNull(index)
}

/**
 * LIFX bulb selection + live control.
 *
 * Selecting (circle CW / CCW, or the phone buttons): put the current bulb back the way it was
 * (unless you adjusted it), move to the next/previous online bulb (sorted by group, then name,
 * wrapping around), save its exact state, and turn it GREEN at its own brightness (on if off).
 *
 * While a bulb is selected:
 *  - DOUBLE_FLICK_UP   -> COLOR mode;  DOUBLE_FLICK_DOWN -> WHITE mode.
 *    Until you pick one, the bulb uses the mode it was already in.
 *  - Arm-raised wrist roll (watch "rollDeg"): COLOR = hue, endless (HUE_ROLL_DEG_PER_TURN per
 *    full color wheel, wraps around); WHITE = warmth, between the bulb's min/max kelvin.
 *  - Palm-up lift (watch "heightCm"): brightness, in either mode.
 *  The first change ends the green highlight; from then on the bulb keeps its new look.
 *
 * Live changes go over the local network (LifxLan, up to ~20/s) and fall back to the cloud API
 * (throttled to stay under 120 requests/minute) if the bulb can't be reached locally.
 * Release: SHAKE (watch app closing), 30 s without any gesture, or the Release button.
 *
 * DOUBLE_TWIST_PALM_DOWN selects ALL online bulbs at once (all turn green, each at its own
 * brightness). Modes, roll and lift then set every bulb to the same color / warmth / brightness.
 * Circling from there goes back to single bulbs.
 */
object BulbSelector {

    // ---- feel ----
    const val HUE_ROLL_DEG_PER_TURN = 150.0      // wrist roll for one trip around the color wheel
    const val KELVIN_ROLL_FULL_RANGE_DEG = 150.0 // wrist roll from warmest to coolest white
    const val LIFT_FULL_RANGE_CM = 30.0          // hand height change for 0% -> 100% brightness
    const val HUE_DIRECTION = 1.0                // flip to -1.0 to reverse
    const val KELVIN_DIRECTION = 1.0             // flip to -1.0 to reverse
    const val AUTO_RELEASE_MS = 30_000L
    private const val MIN_BRIGHTNESS = 0.01

    // ---- plumbing ----
    private const val GREEN = "hue:120 saturation:1.0"
    private const val FADE_S = 0.3
    private const val LAN_INTERVAL_MS = 50L          // max ~20 updates/s to a bulb
    private const val LAN_FADE_MS = 100
    private const val CLOUD_INTERVAL_MS = 600L       // fallback: ~100 requests/min max
    private const val REDISCOVER_MS = 15_000L
    private const val LIST_MAX_AGE_MS = 60_000L
    private const val PREFS = "bulb_selector"
    private const val KEY_PENDING = "pending"         // JSON {bulbId: savedState} (not yet adjusted)
    private const val KEY_LAST_ACTION = "lastActionAt"
    private const val WATCH_PATH = "/selected"
    private const val TAG = "BulbSelector"
    private const val ALL_ID = "all"
    private const val FLASH_DIM_FACTOR = 0.7       // auto-end flash: dip to 70% of the current brightness
    private const val FLASH_DIM_MS = 200L          // how long the dip lasts
    private const val FLASH_DIM_MS_CLOUD = 500L    // cloud is slower, so dip a bit longer

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val client by lazy { LifxClient(BuildConfig.LIFX_TOKEN) }
    private val lan = LifxLan()

    private val _state = MutableStateFlow(SelectorState())
    val state: StateFlow<SelectorState> = _state.asStateFlow()

    private lateinit var app: Context
    private var listFetchedAt = 0L
    private var releaseJob: Job? = null
    private var releaseScheduledAt = 0L
    @Volatile private var initialized = false

    // Live adjustment state (touched from the message thread and the pusher).
    private val focusLock = Any()
    @Volatile private var dirty = false
    private var rollAnchorDeg: Double? = null
    private var rollAnchorValue = 0.0
    private var liftAnchorCm: Double? = null
    @Volatile private var sentRollBlock = 0   // last "rollBlock" sent to the watch
    private var liftAnchorValue = 0.0
    private var lastCloudPushAt = 0L

    /** Call once with any context (safe to call repeatedly). Restores leftovers, starts the pusher. */
    fun init(context: Context) {
        if (initialized) return
        initialized = true
        app = context.applicationContext
        scope.launch { pusherLoop() }
        scope.launch {
            mutex.withLock {
                val last = prefs().getLong(KEY_LAST_ACTION, 0L)
                if (pending().length() == 0) return@withLock
                val remaining = last + AUTO_RELEASE_MS - System.currentTimeMillis()
                if (remaining <= 0) guarded("restore leftover") { restorePending() }
                else scheduleAutoRelease(remaining)
            }
        }
    }

    // ================================ selection ================================

    fun next(context: Context) = step(context, +1)
    fun previous(context: Context) = step(context, -1)

    fun release(context: Context, reason: String = "Released") {
        init(context)
        releaseJob?.cancel()
        scope.launch {
            mutex.withLock {
                guarded("release") {
                    restorePending()
                    setFocus(null)
                    _state.update { it.copy(index = -1, message = reason, releaseAtMs = 0L) }
                    notifyWatch()
                }
            }
        }
    }

    fun refresh(context: Context) {
        init(context)
        scope.launch {
            mutex.withLock {
                guarded("refresh") {
                    ensureLights(force = true)
                    val found = lan.discover()
                    _state.update { it.copy(message = "${it.lights.size} online · $found found on local Wi-Fi") }
                }
            }
        }
    }

    private fun step(context: Context, direction: Int) {
        init(context)
        scope.launch {
            mutex.withLock {
                guarded("select") {
                    ensureLights(force = false)
                    val lights = _state.value.lights
                    if (lights.isEmpty()) {
                        _state.update { it.copy(error = "No online LIFX bulbs found.") }
                        return@guarded
                    }

                    // 1) Put the current bulb back (only if you didn't adjust it).
                    restorePending()

                    // 2) Next/previous, wrapping around.
                    val current = _state.value.index
                    val nextIndex = when {
                        current < 0 -> if (direction > 0) 0 else lights.size - 1
                        else -> Math.floorMod(current + direction, lights.size)
                    }
                    val target = lights[nextIndex]

                    // 3) Read its exact state now, save it, turn it green at its own brightness.
                    val fresh = client.listLights("id:${target.id}").firstOrNull() ?: target
                    savePending(fresh)
                    client.setState(
                        "id:${fresh.id}",
                        JSONObject()
                            .put("power", "on")
                            .put("color", GREEN)
                            .put("brightness", fresh.brightness.coerceAtLeast(0.05))
                            .put("duration", FADE_S),
                    )

                    setFocus(
                        Focus(
                            id = fresh.id,
                            label = fresh.label,
                            mode = if (fresh.hasColor && fresh.saturation > 0.05) BulbMode.COLOR else BulbMode.WHITE,
                            hue = fresh.hue,
                            saturation = fresh.saturation,
                            kelvin = fresh.kelvin,
                            brightness = fresh.brightness,
                            hasColor = fresh.hasColor,
                            minKelvin = fresh.minKelvin,
                            maxKelvin = fresh.maxKelvin,
                            adjusted = false,
                        )
                    )
                    _state.update {
                        it.copy(index = nextIndex, message = "Selected ${fresh.label}",
                            releaseAtMs = System.currentTimeMillis() + AUTO_RELEASE_MS)
                    }
                    notifyWatch()
                    scheduleAutoRelease(AUTO_RELEASE_MS)

                    // Make sure we can reach it over local Wi-Fi for live changes.
                    if (!lan.knows(fresh.id) && SystemClock.elapsedRealtime() - lan.lastDiscoveryAt > REDISCOVER_MS) {
                        scope.launch { lan.discover(); updateLink() }
                    } else {
                        updateLink()
                    }
                }
            }
        }
    }

    /** DOUBLE_TWIST_PALM_DOWN: select every online bulb at once. */
    fun selectAll(context: Context) {
        init(context)
        scope.launch {
            mutex.withLock {
                guarded("select all") {
                    ensureLights(force = false)
                    if (_state.value.lights.isEmpty()) {
                        _state.update { it.copy(error = "No online LIFX bulbs found.") }
                        return@guarded
                    }

                    // 1) Put any previously selected bulb back (only if you didn't adjust it).
                    restorePending()

                    // 2) Read every bulb's exact state now, save it, turn each green at its own brightness.
                    val fresh = client.listLights("all").filter { it.connected }
                        .ifEmpty { _state.value.lights }
                    for (l in fresh) savePending(l)
                    for (l in fresh) {
                        client.setState(
                            "id:${l.id}",
                            JSONObject()
                                .put("power", "on")
                                .put("color", GREEN)
                                .put("brightness", l.brightness.coerceAtLeast(0.05))
                                .put("duration", FADE_S),
                        )
                    }

                    // 3) One shared focus. Warmth range = what every bulb supports.
                    val first = fresh.first()
                    val allColor = fresh.all { it.hasColor }
                    val minK = fresh.maxOf { it.minKelvin }
                    val maxK = maxOf(minK, fresh.minOf { it.maxKelvin })
                    setFocus(
                        Focus(
                            id = ALL_ID,
                            label = "All lights",
                            mode = if (allColor && first.saturation > 0.05) BulbMode.COLOR else BulbMode.WHITE,
                            hue = first.hue,
                            saturation = first.saturation,
                            kelvin = first.kelvin.coerceIn(minK, maxK),
                            brightness = fresh.map { it.brightness }.average(),
                            hasColor = allColor,
                            minKelvin = minK,
                            maxKelvin = maxK,
                            adjusted = false,
                            members = fresh.map { it.id },
                            memberBrightness = fresh.associate { it.id to it.brightness },
                        )
                    )
                    _state.update {
                        it.copy(index = -1, message = "Selected all ${fresh.size} lights",
                            releaseAtMs = System.currentTimeMillis() + AUTO_RELEASE_MS)
                    }
                    notifyWatch()
                    scheduleAutoRelease(AUTO_RELEASE_MS)

                    if (fresh.any { !lan.knows(it.id) } &&
                        SystemClock.elapsedRealtime() - lan.lastDiscoveryAt > REDISCOVER_MS) {
                        scope.launch { lan.discover(); updateLink() }
                    } else {
                        updateLink()
                    }
                }
            }
        }
    }

    // ============================== live control ===============================

    /** DOUBLE_FLICK_UP / DOUBLE_FLICK_DOWN. */
    fun setMode(context: Context, mode: BulbMode) {
        init(context)
        var changed = false
        synchronized(focusLock) {
            val f = _state.value.focus ?: return
            if (mode == BulbMode.COLOR && !f.hasColor) {
                _state.update { it.copy(error = "${f.label} is white-only; no color mode.") }
                return
            }
            val sat = if (mode == BulbMode.COLOR && f.saturation < 0.05) 1.0 else f.saturation
            f.ids.forEach { markAdjusted(it) }
            setFocus(f.copy(mode = mode, saturation = sat, adjusted = true))
            rollAnchorDeg = null
            liftAnchorCm = null
            dirty = true
            changed = true
        }
        if (changed) {
            touchAutoRelease()
            scope.launch { notifyWatch() }
        }
    }

    /** Arm-raised wrist roll since roller mode started (degrees, unbounded). */
    fun onRoll(context: Context, rollDeg: Double) {
        init(context)
        synchronized(focusLock) {
            val f = _state.value.focus ?: return
            val anchor = rollAnchorDeg ?: run {
                rollAnchorDeg = rollDeg
                rollAnchorValue = if (f.mode == BulbMode.COLOR) f.hue else f.kelvin.toDouble()
                rollDeg
            }
            val delta = rollDeg - anchor
            val updated = when (f.mode) {
                BulbMode.COLOR -> {
                    val hue = Math.floorMod(
                        (rollAnchorValue + HUE_DIRECTION * delta * 360.0 / HUE_ROLL_DEG_PER_TURN).roundToInt(), 360,
                    ).toDouble()
                    if (abs(hue - f.hue) < 1.0) return
                    f.copy(hue = hue, saturation = if (f.saturation < 0.05) 1.0 else f.saturation)
                }
                BulbMode.WHITE -> {
                    val span = (f.maxKelvin - f.minKelvin).toDouble()
                    val raw = rollAnchorValue + KELVIN_DIRECTION * delta * span / KELVIN_ROLL_FULL_RANGE_DEG
                    val k = raw.roundToInt().coerceIn(f.minKelvin, f.maxKelvin)
                    // Past the warmest/coolest limit: move the anchor with the wrist, so the overshoot
                    // is forgotten and rolling back changes the warmth at once.
                    if (raw < f.minKelvin || raw > f.maxKelvin) {
                        rollAnchorDeg = rollDeg
                        rollAnchorValue = k.toDouble()
                    }
                    val changes = abs(k - f.kelvin) >= 25
                    // Tell the watch when warmth hits / leaves a limit, so it stops ticking there.
                    val block = rollBlockFor(f.copy(kelvin = if (changes) k else f.kelvin))
                    if (block != sentRollBlock) {
                        sentRollBlock = block
                        scope.launch { notifyWatch(block) }
                    }
                    if (!changes) return
                    f.copy(kelvin = k)
                }
            }
            applyLive(updated)
        }
        touchAutoRelease()
    }

    /** Palm-up hand height change since lift mode started (cm). */
    fun onLift(context: Context, heightCm: Double) {
        init(context)
        synchronized(focusLock) {
            val f = _state.value.focus ?: return
            val anchor = liftAnchorCm ?: run {
                liftAnchorCm = heightCm
                liftAnchorValue = f.brightness
                heightCm
            }
            val raw = liftAnchorValue + (heightCm - anchor) / LIFT_FULL_RANGE_CM
            val b = raw.coerceIn(MIN_BRIGHTNESS, 1.0)
            // Past a limit (e.g. still lifting at 100%): move the anchor with the hand, so the
            // overshoot is forgotten and any movement back the other way changes brightness at once.
            if (raw != b) {
                liftAnchorCm = heightCm
                liftAnchorValue = b
            }
            if (abs(b - f.brightness) < 0.005) return
            applyLive(f.copy(brightness = b))
        }
        touchAutoRelease()
    }

    /**
     * MODE_AUTO_END (roller / lift ended because you held still): quickly dip the selected
     * bulb(s) to FLASH_DIM_FACTOR of their brightness and back. Color is kept.
     */
    fun flash(context: Context) {
        init(context)
        val f = _state.value.focus ?: return
        scope.launch {
            // What each bulb shows right now: the adjusted look, or green at its own brightness.
            fun brightnessOf(id: String) =
                if (f.adjusted) f.brightness else (f.memberBrightness[id] ?: f.brightness).coerceAtLeast(0.05)
            val hue = if (f.adjusted) f.hue else 120.0
            val sat = if (!f.adjusted) 1.0 else if (f.mode == BulbMode.COLOR) f.saturation else 0.0

            val lanIds = f.ids.filter { lan.knows(it) }
            val cloudIds = f.ids - lanIds.toSet()
            try {
                // UDP isn't acknowledged, so send each command twice.
                repeat(2) {
                    lanIds.forEach { lan.setColor(it, hue, sat, brightnessOf(it) * FLASH_DIM_FACTOR, f.kelvin, 0) }
                }
                if (cloudIds.isNotEmpty()) {
                    // Cloud: change brightness only (the color stays as it is).
                    cloudIds.forEach {
                        client.setState("id:$it", JSONObject()
                            .put("brightness", brightnessOf(it) * FLASH_DIM_FACTOR).put("duration", 0))
                    }
                    delay(FLASH_DIM_MS_CLOUD)
                    cloudIds.forEach {
                        client.setState("id:$it", JSONObject().put("brightness", brightnessOf(it)).put("duration", 0))
                    }
                } else {
                    delay(FLASH_DIM_MS)
                }
            } catch (e: Exception) {
                Log.w(TAG, "flash failed", e)
            } finally {
                // Always put the brightness back, even if something above failed.
                repeat(2) {
                    lanIds.forEach { lan.setColor(it, hue, sat, brightnessOf(it), f.kelvin, 0) }
                }
            }
        }
    }

    /** ROLLER_ON/OFF (arm raised/lowered): next roll re-anchors to the bulb's current value. */
    fun resetRollAnchor() = synchronized(focusLock) { rollAnchorDeg = null }

    /** LIFT_ON/OFF: next lift re-anchors to the bulb's current brightness. */
    fun resetLiftAnchor() = synchronized(focusLock) { liftAnchorCm = null }

    /** Caller holds focusLock. */
    private fun applyLive(updated: Focus) {
        if (!updated.adjusted) updated.ids.forEach { markAdjusted(it) }
        setFocus(updated.copy(adjusted = true))
        dirty = true
    }

    /** Sends the latest focus state at most every LAN_INTERVAL_MS (cloud fallback is slower). */
    private suspend fun pusherLoop() {
        while (scope.isActive) {
            delay(LAN_INTERVAL_MS)
            if (!dirty) continue
            val f = _state.value.focus
            if (f == null || !f.adjusted) {
                dirty = false
                continue
            }
            dirty = false
            val sat = if (f.mode == BulbMode.COLOR) f.saturation else 0.0
            var sentLan = true
            for (id in f.ids) {
                if (!lan.setColor(id, f.hue, sat, f.brightness, f.kelvin, LAN_FADE_MS)) sentLan = false
            }
            if (sentLan) {
                setLink("LAN")
                continue
            }
            // Not reachable locally: try a (re)discovery now and then, and use the cloud meanwhile.
            if (SystemClock.elapsedRealtime() - lan.lastDiscoveryAt > REDISCOVER_MS) {
                scope.launch { lan.discover() }
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastCloudPushAt < CLOUD_INTERVAL_MS) {
                dirty = true   // send the newest value once the throttle allows
                continue
            }
            lastCloudPushAt = now
            try {
                client.setState(
                    if (f.isAll) "all" else "id:${f.id}",
                    JSONObject()
                        .put("power", "on")
                        .put("color", colorString(f))
                        .put("brightness", f.brightness)
                        .put("duration", CLOUD_INTERVAL_MS / 1000.0),
                )
                setLink("cloud")
            } catch (e: Exception) {
                _state.update { it.copy(error = e.message ?: e.toString()) }
            }
        }
    }

    private fun colorString(f: Focus): String =
        if (f.mode == BulbMode.COLOR) String.format(Locale.US, "hue:%.1f saturation:%.3f", f.hue, f.saturation)
        else String.format(Locale.US, "kelvin:%d saturation:0", f.kelvin)

    // ============================== helpers ===============================

    private fun setFocus(f: Focus?) {
        synchronized(focusLock) {
            if (f?.id != _state.value.focus?.id) {   // new bulb: next roll/lift re-anchors
                rollAnchorDeg = null
                liftAnchorCm = null
            }
            _state.update { it.copy(focus = f) }
        }
    }

    private fun setLink(link: String) {
        if (_state.value.link != link) _state.update { it.copy(link = link) }
    }

    private fun updateLink() {
        val f = _state.value.focus ?: return
        setLink(if (f.ids.all { lan.knows(it) }) "LAN" else "cloud")
    }

    /** The bulb was changed on purpose: don't restore it when moving on. */
    private fun markAdjusted(id: String) {
        val p = pending()
        if (p.has(id)) {
            p.remove(id)
            prefs().edit().putString(KEY_PENDING, p.toString()).apply()
        }
    }

    /** Keep the 30 s auto-release from firing while you're actively adjusting. */
    private fun touchAutoRelease() {
        val now = System.currentTimeMillis()
        if (now - releaseScheduledAt < 1_000) return
        scheduleAutoRelease(AUTO_RELEASE_MS)
        _state.update { it.copy(releaseAtMs = now + AUTO_RELEASE_MS) }
    }

    private fun scheduleAutoRelease(delayMs: Long) {
        releaseScheduledAt = System.currentTimeMillis()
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

    /** Put every saved (not adjusted) bulb back exactly as it was; keeps failures for a retry. */
    private suspend fun restorePending() {
        val pending = pending()
        for (id in pending.keys().asSequence().toList()) {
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
            prefs().edit().putString(KEY_PENDING, pending.toString()).apply()
        }
    }

    private fun savePending(light: LifxLight) {
        val pending = pending()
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
        prefs().edit()
            .putString(KEY_PENDING, pending.toString())
            .putLong(KEY_LAST_ACTION, System.currentTimeMillis())
            .apply()
    }

    /**
     * Which wrist-roll direction (in raw watch roll degrees) can't change anything right now:
     * +1 / -1 when white-mode warmth is at its limit in that direction, else 0.
     * Color mode never blocks (hue wraps around).
     */
    private fun rollBlockFor(f: Focus?): Int {
        if (f == null || f.mode != BulbMode.WHITE) return 0
        val up = if (KELVIN_DIRECTION > 0) 1 else -1   // roll direction that raises kelvin
        return when {
            f.kelvin >= f.maxKelvin - 25 -> up
            f.kelvin <= f.minKelvin + 25 -> -up
            else -> 0
        }
    }

    /**
     * Tell the watch which bulb is selected and its mode (empty label = nothing selected).
     * @param rollBlock from onRoll (computed from the value just applied); null = work it out here.
     */
    private suspend fun notifyWatch(rollBlock: Int? = null) {
        val s = _state.value
        val f = s.focus
        val block = rollBlock ?: rollBlockFor(f).also { sentRollBlock = it }
        try {
            val payload = JSONObject()
                .put("label", f?.label ?: "")
                .put("position", if (f != null && !f.isAll) s.index + 1 else 0)
                .put("count", s.lights.size)
                .put("mode", f?.mode?.name?.lowercase(Locale.US) ?: "")
                .put("rollBlock", block)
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

    private fun prefs() = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun pending() = JSONObject(prefs().getString(KEY_PENDING, "{}") ?: "{}")
}
