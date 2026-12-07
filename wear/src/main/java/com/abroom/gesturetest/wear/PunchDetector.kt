package com.abroom.gesturetest.wear

import kotlin.math.abs

/**
 * Detects PUNCH (thrust the arm forward, toward the hand) and PULL (yank it back toward you)
 * from the linear-acceleration sensor (m/s^2, gravity removed).
 *
 * X points along the forearm toward the hand (left wrist, buttons toward the hand), so a punch
 * starts with +X acceleration and a pull with -X. On the other wrist the two may be swapped.
 *
 * To avoid confusing these with flicks/swipes/shakes, a punch/pull must:
 *  - peak at TRIGGER or more on X,
 *  - be mostly along X (DOMINANCE vs. the other two axes), and
 *  - involve little rotation (gyro stays under MAX_ROTATION_RAD_S).
 */
class PunchDetector(private val onPunch: (GestureResult) -> Unit) {

    companion object {
        const val START = 6.0f                 // m/s^2: start watching
        const val TRIGGER = 12.0f              // m/s^2: X peak needed to count
        const val QUIET_NS = 150_000_000L      // 0.15 s of calm ends the movement
        const val MAX_NS = 600_000_000L
        const val REFRACTORY_NS = 400_000_000L
        const val DOMINANCE = 1.5f             // X peak vs. the larger of Y/Z peaks
        const val MAX_ROTATION_RAD_S = 2.5f    // more rotation than this = not a punch
    }

    private var active = false
    private var startNs = 0L
    private var quietSinceNs = -1L
    private var refractoryUntilNs = 0L
    private val peak = FloatArray(3)
    private var firstSign = 0
    private var gyroMagnitude = 0f
    private var gyroPeak = 0f

    fun onGyroMagnitude(magnitude: Float) {
        gyroMagnitude = magnitude
    }

    fun reset() {
        active = false
        refractoryUntilNs = 0L
    }

    fun onSample(timestampNs: Long, x: Float, y: Float, z: Float) {
        val maxAbs = maxOf(abs(x), abs(y), abs(z))

        if (!active) {
            if (timestampNs < refractoryUntilNs || maxAbs < START) return
            active = true
            startNs = timestampNs
            quietSinceNs = -1L
            peak.fill(0f)
            firstSign = 0
            gyroPeak = 0f
        }

        val v = floatArrayOf(x, y, z)
        for (i in 0..2) if (abs(v[i]) > peak[i]) peak[i] = abs(v[i])
        if (firstSign == 0 && abs(x) >= START) firstSign = if (x > 0f) 1 else -1
        if (gyroMagnitude > gyroPeak) gyroPeak = gyroMagnitude

        if (maxAbs < START / 2f) {
            if (quietSinceNs < 0) quietSinceNs = timestampNs
        } else {
            quietSinceNs = -1L
        }

        val ended = (quietSinceNs >= 0 && timestampNs - quietSinceNs >= QUIET_NS) ||
            timestampNs - startNs >= MAX_NS
        if (!ended) return
        active = false

        val ratio = peak[0] / maxOf(peak[1], peak[2], 0.01f)
        val isPunchOrPull = peak[0] >= TRIGGER && ratio >= DOMINANCE &&
            gyroPeak <= MAX_ROTATION_RAD_S && firstSign != 0
        if (!isPunchOrPull) return

        refractoryUntilNs = timestampNs + REFRACTORY_NS
        onPunch(
            GestureResult(
                name = if (firstSign > 0) "PUNCH" else "PULL",
                axis = 'X',
                sign = firstSign,
                peak = peak[0],
                ratio = ratio,
                strokes = 0,
                durationMs = (timestampNs - startNs) / 1_000_000L,
                unit = "m/s²",
            )
        )
    }
}
