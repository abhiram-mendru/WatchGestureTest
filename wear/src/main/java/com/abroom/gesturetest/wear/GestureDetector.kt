package com.abroom.gesturetest.wear

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Detects wrist gestures from gyroscope samples (rad/s).
 *
 * Axes, for a watch on the LEFT wrist with the buttons toward the hand:
 *   X = along the forearm (toward the hand)  -> rotation about X is a wrist TWIST
 *   Y = toward 12 o'clock                     -> rotation about Y is the hand FLICKING up/down
 *   Z = out of the screen                     -> rotation about Z is the forearm SWIPING left/right
 *
 * How it works ("strokes"):
 *  - A movement segment starts when any axis passes TRIGGER, and ends once the watch has been
 *    fairly still for QUIET_NS (or after MAX_SEGMENT_NS).
 *  - During the segment, each burst of strong rotation in one direction on an axis is a "stroke".
 *    A twist = out-stroke (+ usually a return stroke). A double twist = two out-strokes.
 *  - The axis with the biggest peak wins. Direction = sign of its first stroke.
 *  - 5+ strokes on the main axis = SHAKE (rapid back-and-forth for about half a second or more).
 *  - 2+ strokes in the first direction = DOUBLE_<gesture>.
 *  - If two axes are about equally strong = UNCLEAR.
 *
 * Air circles: tracing a circle with your hand (pivoting at the elbow, like stirring a big pot)
 * makes the Y and Z rotation rates rotate around each other. The detector keeps a running total
 * of that angle; 270+ degrees in one direction = CIRCLE_CW / CIRCLE_CCW (checked before everything else).
 *
 * Tune the constants below; the phone log shows peak/ratio/strokes for every event.
 */
class GestureDetector(private val onGesture: (GestureResult) -> Unit) {

    companion object {
        const val TRIGGER = 3.0f                 // rad/s needed to start a segment
        const val STRONG_ENTER = 1.8f            // rad/s: a stroke starts above this...
        const val STRONG_EXIT = 1.0f             // ...and ends below this (hysteresis)
        const val QUIET_NS = 220_000_000L        // 0.22 s of stillness ends the segment
        const val MAX_SEGMENT_NS = 1_500_000_000L
        const val REFRACTORY_NS = 250_000_000L   // ignore motion briefly after a gesture
        const val DOMINANCE = 1.4f               // main axis peak vs. next axis
        const val SHAKE_MIN_STROKES = 5          // strokes on the main axis that count as a shake
        const val CIRCLE_MIN_RATE = 1.5f         // rad/s of Y/Z rotation needed to track a circle
        const val CIRCLE_MIN_TURN_DEG = 270f     // how much of a circle you must trace
        const val CIRCLE_MAX_STEP_DEG = 90f      // bigger jumps between samples break the circle

        private val AXIS_NAMES = charArrayOf('X', 'Y', 'Z')

        fun gestureName(axis: Int, sign: Int): String = when (axis) {
            0 -> if (sign < 0) "TWIST_PALM_UP" else "TWIST_PALM_DOWN"
            1 -> if (sign < 0) "FLICK_UP" else "FLICK_DOWN"
            else -> if (sign > 0) "SWIPE_LEFT" else "SWIPE_RIGHT"
        }
    }

    private var active = false
    private var segmentStartNs = 0L
    private var quietSinceNs = -1L
    private var refractoryUntilNs = 0L

    // Air-circle tracking runs continuously so the part of the circle before the trigger counts too.
    private var runTurnDeg = 0f
    private var prevThetaDeg = Float.NaN

    private val peak = FloatArray(3)
    private val state = IntArray(3)                       // -1 strong negative, 0 weak, +1 strong positive
    private val strokeSigns = Array(3) { ArrayList<Int>() }
    private val strokeTimes = Array(3) { ArrayList<Long>() }

    fun reset() {
        active = false
        refractoryUntilNs = 0L
        runTurnDeg = 0f
        prevThetaDeg = Float.NaN
    }

    private fun beginSegment(t: Long) {
        active = true
        segmentStartNs = t
        quietSinceNs = -1L
        peak.fill(0f)
        state.fill(0)
        for (i in 0..2) {
            strokeSigns[i].clear()
            strokeTimes[i].clear()
        }
    }

    /** @param timestampNs SensorEvent.timestamp; x/y/z in rad/s. */
    fun onSample(timestampNs: Long, x: Float, y: Float, z: Float) {
        val maxAbs = maxOf(abs(x), abs(y), abs(z))
        trackCircle(y, z)

        if (!active) {
            if (timestampNs < refractoryUntilNs || maxAbs < TRIGGER) return
            beginSegment(timestampNs)
        }

        val v = floatArrayOf(x, y, z)
        for (i in 0..2) {
            val a = abs(v[i])
            val s = if (v[i] > 0f) 1 else -1
            if (a > peak[i]) peak[i] = a
            when {
                state[i] == 0 -> if (a >= STRONG_ENTER) startStroke(i, s, timestampNs)
                a < STRONG_EXIT -> state[i] = 0
                s != state[i] && a >= STRONG_ENTER -> startStroke(i, s, timestampNs) // direct reversal
            }
        }

        if (maxAbs < STRONG_EXIT) {
            if (quietSinceNs < 0) quietSinceNs = timestampNs
        } else {
            quietSinceNs = -1L
        }

        val quietLongEnough = quietSinceNs >= 0 && timestampNs - quietSinceNs >= QUIET_NS
        val tooLong = timestampNs - segmentStartNs >= MAX_SEGMENT_NS
        if (quietLongEnough || tooLong) {
            active = false
            refractoryUntilNs = timestampNs + REFRACTORY_NS
            classify(timestampNs - segmentStartNs)?.let(onGesture)
            runTurnDeg = 0f
        }
    }

    /** Unwrapped angle of the (Y, Z) rotation-rate vector while it keeps turning smoothly. */
    private fun trackCircle(y: Float, z: Float) {
        if (hypot(y, z) < CIRCLE_MIN_RATE) {
            prevThetaDeg = Float.NaN
            if (!active) runTurnDeg = 0f
            return
        }
        val theta = Math.toDegrees(atan2(z.toDouble(), y.toDouble())).toFloat()
        if (!prevThetaDeg.isNaN()) {
            var d = theta - prevThetaDeg
            if (d > 180f) d -= 360f
            if (d < -180f) d += 360f
            if (abs(d) <= CIRCLE_MAX_STEP_DEG) runTurnDeg += d else runTurnDeg = 0f
        }
        prevThetaDeg = theta
    }

    private fun startStroke(axis: Int, sign: Int, t: Long) {
        state[axis] = sign
        strokeSigns[axis].add(sign)
        strokeTimes[axis].add(t)
    }

    private fun classify(durationNs: Long): GestureResult? {
        val order = (0..2).sortedByDescending { peak[it] }
        val main = order[0]
        val ratio = peak[main] / maxOf(peak[order[1]], 0.01f)
        val signs = strokeSigns[main]

        if (abs(runTurnDeg) >= CIRCLE_MIN_TURN_DEG) {
            return GestureResult(
                name = if (runTurnDeg > 0f) "CIRCLE_CW" else "CIRCLE_CCW",   // swapped to match how it feels on the wrist
                axis = AXIS_NAMES[main],
                sign = if (runTurnDeg > 0f) 1 else -1,
                peak = peak[main],
                ratio = ratio,
                strokes = signs.size,
                durationMs = durationNs / 1_000_000L,
                turnDeg = runTurnDeg,
            )
        }
        if (signs.isEmpty()) return null

        val first = signs[0]
        val sameDirection = signs.count { it == first }
        val total = signs.size

        val name = when {
            total >= SHAKE_MIN_STROKES -> "SHAKE"
            ratio < DOMINANCE -> "UNCLEAR"
            sameDirection >= 2 -> "DOUBLE_" + gestureName(main, first)
            else -> gestureName(main, first)
        }

        return GestureResult(
            name = name,
            axis = AXIS_NAMES[main],
            sign = first,
            peak = peak[main],
            ratio = ratio,
            strokes = total,
            durationMs = durationNs / 1_000_000L,
        )
    }
}

data class GestureResult(
    val name: String,
    val axis: Char,
    val sign: Int,
    val peak: Float,
    val ratio: Float,
    val strokes: Int,
    val durationMs: Long,
    val turnDeg: Float = 0f,        // air circles: how far around the circle you went
    val unit: String = "rad/s",     // unit of peak: rad/s (gyro) or m/s² (punch/pull)
)
