package com.abroom.gesturetest.wear

import kotlin.math.abs

/**
 * Detects simple wrist gestures from gyroscope samples (rad/s).
 *
 * Axes, for a watch on the LEFT wrist with the button side toward the hand:
 *   X = along the forearm (toward the hand)  -> rotation about X is a wrist TWIST
 *   Y = toward 12 o'clock                     -> rotation about Y is the hand FLICKING up/down
 *   Z = out of the screen                     -> rotation about Z is the forearm SWIPING left/right
 *
 * How it works: when any axis passes TRIGGER, it records a short window, then picks the
 * axis with the biggest peak. The direction is the sign of that axis's FIRST strong reading,
 * so the "return" movement after a gesture doesn't flip it. Several back-and-forth reversals
 * on the main axis = SHAKE. If two axes are similarly strong, it reports UNCLEAR.
 *
 * Tune the constants below while testing; the phone log shows the peak/ratio for each event.
 */
class GestureDetector(private val onGesture: (GestureResult) -> Unit) {

    companion object {
        const val TRIGGER = 3.0f            // rad/s needed to start a gesture
        const val REVERSAL_LEVEL = 1.8f     // rad/s counted as a "strong" reading for direction/reversals
        const val WINDOW_NS = 400_000_000L  // how long to watch after the trigger (0.4 s)
        const val REFRACTORY_NS = 500_000_000L // ignore motion for 0.5 s after a gesture
        const val DOMINANCE = 1.4f          // main axis peak must be this many times the next axis
        const val SHAKE_REVERSALS = 2       // direction changes on the main axis that count as a shake

        private val AXIS_NAMES = charArrayOf('X', 'Y', 'Z')

        fun gestureName(axis: Int, sign: Int): String = when (axis) {
            0 -> if (sign < 0) "TWIST_PALM_UP" else "TWIST_PALM_DOWN"
            1 -> if (sign < 0) "FLICK_UP" else "FLICK_DOWN"
            else -> if (sign > 0) "SWIPE_LEFT" else "SWIPE_RIGHT"
        }
    }

    private var capturing = false
    private var windowStartNs = 0L
    private var refractoryUntilNs = 0L

    private val peak = FloatArray(3)
    private val firstSign = IntArray(3)
    private val lastStrongSign = IntArray(3)
    private val reversals = IntArray(3)

    fun reset() {
        capturing = false
        refractoryUntilNs = 0L
        clearWindow()
    }

    private fun clearWindow() {
        peak.fill(0f)
        firstSign.fill(0)
        lastStrongSign.fill(0)
        reversals.fill(0)
    }

    /** @param timestampNs SensorEvent.timestamp; x/y/z in rad/s. */
    fun onSample(timestampNs: Long, x: Float, y: Float, z: Float) {
        val v = floatArrayOf(x, y, z)

        if (!capturing) {
            if (timestampNs < refractoryUntilNs) return
            if (maxOf(abs(x), abs(y), abs(z)) < TRIGGER) return
            capturing = true
            windowStartNs = timestampNs
            clearWindow()
        }

        for (i in 0..2) {
            val a = abs(v[i])
            if (a > peak[i]) peak[i] = a
            if (a >= REVERSAL_LEVEL) {
                val s = if (v[i] > 0f) 1 else -1
                if (firstSign[i] == 0) firstSign[i] = s
                if (lastStrongSign[i] != 0 && s != lastStrongSign[i]) reversals[i]++
                lastStrongSign[i] = s
            }
        }

        val elapsed = timestampNs - windowStartNs
        if (elapsed >= WINDOW_NS) {
            capturing = false
            refractoryUntilNs = timestampNs + REFRACTORY_NS
            onGesture(classify(elapsed))
        }
    }

    private fun classify(elapsedNs: Long): GestureResult {
        val order = (0..2).sortedByDescending { peak[it] }
        val main = order[0]
        val second = order[1]
        val ratio = peak[main] / maxOf(peak[second], 0.01f)
        val sign = firstSign[main]

        val name = when {
            reversals[main] >= SHAKE_REVERSALS -> "SHAKE"
            ratio < DOMINANCE -> "UNCLEAR"
            else -> gestureName(main, sign)
        }

        return GestureResult(
            name = name,
            axis = AXIS_NAMES[main],
            sign = sign,
            peak = peak[main],
            ratio = ratio,
            reversals = reversals[main],
            durationMs = elapsedNs / 1_000_000L,
        )
    }
}

data class GestureResult(
    val name: String,
    val axis: Char,
    val sign: Int,
    val peak: Float,
    val ratio: Float,
    val reversals: Int,
    val durationMs: Long,
)
