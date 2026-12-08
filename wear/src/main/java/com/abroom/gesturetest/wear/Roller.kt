package com.abroom.gesturetest.wear

import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * The "roller": a 0-100 level (whole percents) controlled two ways:
 *  - Wrist roll (only while roller mode is on): rolling the wrist like turning a knob. It's relative,
 *    so wherever your wrist is when roller mode turns on = the current level. Rolling past 0 or 100
 *    is forgotten, so rolling back the other way changes the level right away.
 *    The roll is measured by adding up the gyroscope's rotation around the forearm (X axis),
 *    so it works in any arm position, including with the arm raised straight up.
 *  - Touch bezel / rotary input (any time): each step nudges the level.
 *
 * If turning your wrist or the bezel the "wrong" way makes the level go up, flip the
 * corresponding *_DIRECTION constant.
 */
class Roller(
    private val onLevelChanged: (level: Int, source: String) -> Unit,
    private val onRollTick: (direction: Int) -> Unit = {},   // +1 / -1 = direction of raw roll
) {

    companion object {
        const val FULL_RANGE_DEG = 90f        // degrees of wrist roll for 0 -> 100
        const val ROLL_DIRECTION = 1f         // set to -1f to reverse the roll
        const val BEZEL_PX_PER_STEP = 20f     // rotary pixels per step; tune if bezel feels too fast/slow
        const val BEZEL_STEP = 2              // level change per bezel step (percent)
        const val BEZEL_DIRECTION = 1f        // set to -1f to reverse the bezel
        const val ROLL_TICK_DEG = 5f          // haptic tick every this many degrees of wrist roll
        private const val MAX_DT_NS = 100_000_000L  // ignore gaps longer than 0.1 s between samples
    }

    var level: Int = 50
        private set

    var active: Boolean = false
        private set

    private var rollDeg = 0f          // wrist roll since roller mode turned on (or the last bezel step)

    /** Total wrist roll since roller mode turned on (degrees, unbounded; the bezel doesn't change it). */
    var totalRollDeg = 0f
        private set
    private var baseLevel = level
    private var lastGyroNs = 0L
    private var lastTickIndex = 0
    private var bezelAccumulator = 0f

    fun setActive(enabled: Boolean) {
        active = enabled
        rollDeg = 0f
        totalRollDeg = 0f
        baseLevel = level
        lastGyroNs = 0L
        lastTickIndex = 0
    }

    /** @param rollRate gyroscope X (rad/s): rotation around the forearm. */
    fun onGyro(timestampNs: Long, rollRate: Float) {
        val previous = lastGyroNs
        lastGyroNs = timestampNs
        if (!active || previous == 0L) return

        val dtNs = timestampNs - previous
        if (dtNs <= 0L || dtNs > MAX_DT_NS) return
        val stepDeg = Math.toDegrees(rollRate.toDouble()).toFloat() * (dtNs / 1_000_000_000f)
        rollDeg += stepDeg
        totalRollDeg += stepDeg

        // Tick every ROLL_TICK_DEG of roll, always (even at 0/100 or in endless color mode).
        val tickIndex = floor(totalRollDeg / ROLL_TICK_DEG).toInt()
        if (tickIndex != lastTickIndex) {
            val direction = if (tickIndex > lastTickIndex) 1 else -1
            lastTickIndex = tickIndex
            onRollTick(direction)
        }

        val raw = baseLevel + ROLL_DIRECTION * rollDeg * 100f / FULL_RANGE_DEG
        val target = raw.roundToInt().coerceIn(0, 100)
        if (raw > 100f || raw < 0f) {   // past a limit: drop the overshoot so rolling back responds at once
            baseLevel = target
            rollDeg = 0f
        }
        if (target != level) {
            level = target
            onLevelChanged(level, "roll")
        }
    }

    /** @param pixels RotaryScrollEvent.verticalScrollPixels */
    fun onRotary(pixels: Float) {
        bezelAccumulator += BEZEL_DIRECTION * pixels
        val steps = (bezelAccumulator / BEZEL_PX_PER_STEP).toInt()
        if (steps == 0) return
        bezelAccumulator -= steps * BEZEL_PX_PER_STEP

        val target = (level + steps * BEZEL_STEP).coerceIn(0, 100)
        if (target != level) {
            level = target
            // Re-anchor the roll so the bezel and roll don't fight each other.
            baseLevel = level
            rollDeg = 0f
            onLevelChanged(level, "bezel")
        }
    }
}
