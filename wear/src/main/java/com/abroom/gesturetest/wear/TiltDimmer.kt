package com.abroom.gesturetest.wear

import kotlin.math.roundToInt

/**
 * A 0-100 "dimmer" level (whole percents) controlled two ways:
 *  - Tilt (only while dimmer mode is on): rolling the wrist like turning a knob. It's relative,
 *    so wherever your wrist is when dimmer mode turns on = the current level.
 *    The roll is measured by adding up the gyroscope's rotation around the forearm (X axis),
 *    so it works in any arm position, including with the arm raised straight up.
 *  - Touch bezel / rotary input (any time): each step nudges the level.
 *
 * If turning your wrist or the bezel the "wrong" way makes the level go up, flip the
 * corresponding *_DIRECTION constant.
 */
class TiltDimmer(private val onLevelChanged: (level: Int, source: String) -> Unit) {

    companion object {
        const val FULL_RANGE_DEG = 90f        // degrees of wrist roll for 0 -> 100
        const val TILT_DIRECTION = 1f         // set to -1f to reverse tilt
        const val BEZEL_PX_PER_STEP = 20f     // rotary pixels per step; tune if bezel feels too fast/slow
        const val BEZEL_STEP = 2              // level change per bezel step (percent)
        const val BEZEL_DIRECTION = 1f        // set to -1f to reverse the bezel
        private const val MAX_DT_NS = 100_000_000L  // ignore gaps longer than 0.1 s between samples
    }

    var level: Int = 50
        private set

    var tiltEnabled: Boolean = false
        private set

    private var rollDeg = 0f          // wrist roll since dimmer mode turned on (or the last bezel step)
    private var baseLevel = level
    private var lastGyroNs = 0L
    private var bezelAccumulator = 0f

    fun setTiltEnabled(enabled: Boolean) {
        tiltEnabled = enabled
        rollDeg = 0f
        baseLevel = level
        lastGyroNs = 0L
    }

    /** @param rollRate gyroscope X (rad/s): rotation around the forearm. */
    fun onGyro(timestampNs: Long, rollRate: Float) {
        val previous = lastGyroNs
        lastGyroNs = timestampNs
        if (!tiltEnabled || previous == 0L) return

        val dtNs = timestampNs - previous
        if (dtNs <= 0L || dtNs > MAX_DT_NS) return
        rollDeg += Math.toDegrees(rollRate.toDouble()).toFloat() * (dtNs / 1_000_000_000f)

        val target = (baseLevel + TILT_DIRECTION * rollDeg * 100f / FULL_RANGE_DEG).roundToInt().coerceIn(0, 100)
        if (target != level) {
            level = target
            onLevelChanged(level, "tilt")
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
            // Re-anchor tilt so the bezel and tilt don't fight each other.
            baseLevel = level
            rollDeg = 0f
            onLevelChanged(level, "bezel")
        }
    }
}
