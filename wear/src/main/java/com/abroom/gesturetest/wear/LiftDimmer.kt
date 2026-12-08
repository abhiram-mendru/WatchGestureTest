package com.abroom.gesturetest.wear

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * "Lift" dimmer: a second, separate 0-100 level, active while your palm faces up.
 * The level follows your HAND HEIGHT (cm), estimated by fusing the gyroscope and accelerometer:
 *
 *  1. Tilt (complementary filter): the gyroscope rotates a running "gravity direction" estimate
 *     (fast, smooth, but drifts slowly); the accelerometer gently corrects it whenever it reads
 *     about 1 g, i.e. when the hand isn't accelerating (slow, but never drifts).
 *  2. Elbow pivot: forearm angle above horizontal -> wrist height = forearm length * sin(angle).
 *  3. Extra up/down movement (e.g. lifting from the shoulder without tilting the forearm):
 *     the accelerometer minus gravity, along "up", integrated twice during each movement.
 *     The speed resets to zero whenever the hand holds still (so drift can't build up), and only
 *     the part NOT already explained by the elbow pivot is added.
 *
 * It's relative: wherever your hand is when lift mode starts = the current level.
 * FULL_RANGE_CM of height change covers 0 -> 100. Moving past 0 or 100 is forgotten: the
 * reference point moves with the hand, so reversing direction changes the level right away.
 *
 * Lift mode ends when you turn your palm away from facing up (more than EXIT_ROLL_DEG for
 * EXIT_HOLD_NS). Raising or lowering the hand alone never ends it.
 *
 * Feed it with onGyro() (rad/s) and onAccel() (raw accelerometer incl. gravity, m/s^2).
 */
class LiftDimmer(
    private val onLevelChanged: (Int) -> Unit,
    private val onExit: () -> Unit,
) {
    companion object {
        // --- mapping ---
        const val FULL_RANGE_CM = 30f           // hand height change for 0 -> 100
        const val DIRECTION = 1f                // set to -1f to reverse (raising = lower level)
        const val FOREARM_LENGTH_M = 0.30f      // elbow-to-watch distance used for the pivot part
        const val USE_TRANSLATION = false        // false = forearm angle only (most robust)

        // --- leaving lift mode ---
        const val EXIT_ROLL_DEG = 50f           // palm turned this far from "up" ends lift mode
        const val EXIT_HOLD_NS = 300_000_000L   // ...for at least this long
        const val MIN_ROLL_SIGNAL = 3f          // m/s^2: below this (forearm near vertical) skip the palm check

        // --- sensor fusion (tuned in simulation; see README) ---
        private const val G = 9.81f
        private const val TILT_TAU_S = 0.5f         // accelerometer correction time constant
        private const val ACCEL_TRUST_BAND = 0.4f   // only correct tilt when |accel| is within this of 1 g
        private const val MOVE_ACC = 0.3f           // m/s^2 (smoothed) linear accel = moving (minimum)
        private const val MOVE_GYRO = 0.4f          // rad/s (smoothed) rotation = moving
        private const val SMOOTH_TAU_S = 0.05f
        private const val STILL_S = 0.12f           // still this long = zero-velocity reset
        private const val MAX_BURST_S = 2f          // force a reset if "moving" lasts longer
        private const val VEL_LEAK_TAU_S = 6f
        private const val MIN_RESIDUAL_M = 0.02f    // ignore smaller extra movement (noise)
        private const val MAX_RESIDUAL_M = 0.40f    // ignore implausible extra movement
        private const val CALIBRATION_S = 0.4f      // learn the sensor noise floor at the start
        private const val MAX_DT_S = 0.1f
    }

    var level: Int = 50
        private set

    var active: Boolean = false
        private set

    /** Estimated hand height change since lift mode started (cm), for display/debugging. */
    var heightChangeCm: Float = 0f
        private set

    // latest gyroscope reading
    private var wx = 0f
    private var wy = 0f
    private var wz = 0f

    // fused gravity direction (accelerometer "reading" convention: points up, |g| = 9.81)
    private val g = FloatArray(3)
    private var gReady = false
    private var lastAccelNs = 0L

    // movement / translation state
    private var moving = false
    private var stillS = 0f
    private var burstS = 0f
    private var velocity = 0f
    private var displacement = 0f
    private var burstPivot0 = 0f
    private var committed = 0f
    private var linSmooth = 0f
    private var gyroSmooth = 0f
    private var elapsedS = 0f
    private var noiseSum = 0f
    private var noiseN = 0
    private var moveAcc = MOVE_ACC

    private var baseHeight = Float.NaN
    private var levelAnchorHeight = Float.NaN   // hand height that maps to baseLevel
    private var baseLevel = level
    private var awaySinceNs = -1L

    fun start() {
        active = true
        gReady = false
        lastAccelNs = 0L
        moving = false
        stillS = 0f; burstS = 0f; velocity = 0f; displacement = 0f; committed = 0f
        linSmooth = 0f; gyroSmooth = 0f
        elapsedS = 0f; noiseSum = 0f; noiseN = 0; moveAcc = MOVE_ACC
        baseHeight = Float.NaN
        baseLevel = level
        awaySinceNs = -1L
        heightChangeCm = 0f
    }

    fun stop() {
        active = false
    }

    fun onGyro(x: Float, y: Float, z: Float) {
        wx = x; wy = y; wz = z
    }

    fun onAccel(timestampNs: Long, ax: Float, ay: Float, az: Float) {
        if (!active) return
        if (!gReady) {
            g[0] = ax; g[1] = ay; g[2] = az
            normalizeG()
            gReady = true
            lastAccelNs = timestampNs
            return
        }
        val dt = (timestampNs - lastAccelNs) / 1_000_000_000f
        lastAccelNs = timestampNs
        if (dt <= 0f || dt > MAX_DT_S) return

        // 1) Tilt: rotate the gravity estimate with the gyro (g -= (w x g) dt) ...
        val cx = wy * g[2] - wz * g[1]
        val cy = wz * g[0] - wx * g[2]
        val cz = wx * g[1] - wy * g[0]
        g[0] -= cx * dt; g[1] -= cy * dt; g[2] -= cz * dt
        // ... and nudge it toward the accelerometer when the hand isn't accelerating.
        val aNorm = sqrt(ax * ax + ay * ay + az * az)
        if (abs(aNorm - G) < ACCEL_TRUST_BAND) {
            val k = dt / (TILT_TAU_S + dt)
            g[0] += k * (ax - g[0]); g[1] += k * (ay - g[1]); g[2] += k * (az - g[2])
        }
        normalizeG()

        // Is the palm still facing up? Roll around the forearm: 0 = palm straight up.
        val rollSignal = hypot(g[1], g[2])
        if (rollSignal >= MIN_ROLL_SIGNAL) {
            val rollDeg = Math.toDegrees(atan2(g[1].toDouble(), (-g[2]).toDouble())).toFloat()
            if (abs(rollDeg) > EXIT_ROLL_DEG) {
                if (awaySinceNs < 0) {
                    awaySinceNs = timestampNs
                } else if (timestampNs - awaySinceNs >= EXIT_HOLD_NS) {
                    active = false
                    onExit()
                    return
                }
            } else {
                awaySinceNs = -1L
            }
        }

        // 2) Elbow pivot: wrist height = L * sin(forearm elevation) = L * (g_x / |g|).
        val pivot = FOREARM_LENGTH_M * g[0] / G

        // 3) Extra vertical movement from the accelerometer.
        var height = pivot
        if (USE_TRANSLATION) {
            val lx = ax - g[0]; val ly = ay - g[1]; val lz = az - g[2]
            val linNorm = sqrt(lx * lx + ly * ly + lz * lz)
            val linUp = (lx * g[0] + ly * g[1] + lz * g[2]) / G

            val s = (dt / SMOOTH_TAU_S).coerceAtMost(1f)
            linSmooth += s * (linNorm - linSmooth)
            gyroSmooth += s * (sqrt(wx * wx + wy * wy + wz * wz) - gyroSmooth)

            elapsedS += dt
            if (elapsedS < CALIBRATION_S) {   // the hand is held still when lift mode starts
                noiseSum += linSmooth; noiseN++
                moveAcc = maxOf(MOVE_ACC, 2.5f * noiseSum / noiseN)
            }
            val movingNow = linSmooth > moveAcc || gyroSmooth > MOVE_GYRO

            if (movingNow && !moving) {
                moving = true
                velocity = 0f; displacement = 0f; burstS = 0f
                burstPivot0 = pivot
            }
            if (moving) {   // keep integrating through brief pauses until the hand is really still
                burstS += dt
                velocity += linUp * dt
                velocity *= (1f - dt / VEL_LEAK_TAU_S)
                displacement += velocity * dt
            }
            if (movingNow) stillS = 0f else stillS += dt

            if (moving && (stillS >= STILL_S || burstS >= MAX_BURST_S)) {
                if (stillS >= STILL_S) {   // only trust movements that ended at rest
                    val residual = displacement - (pivot - burstPivot0)
                    if (abs(residual) in MIN_RESIDUAL_M..MAX_RESIDUAL_M) committed += residual
                }
                moving = false
                velocity = 0f; displacement = 0f
            }
            val live = if (moving) displacement - (pivot - burstPivot0) else 0f
            height = pivot + committed + live
        }

        if (baseHeight.isNaN()) {
            baseHeight = height
            levelAnchorHeight = height
            return
        }
        heightChangeCm = (height - baseHeight) * 100f   // since lift mode started (sent to the phone)
        val raw = baseLevel + DIRECTION * (height - levelAnchorHeight) * 100f * 100f / FULL_RANGE_CM
        val target = raw.roundToInt().coerceIn(0, 100)
        if (raw > 100f || raw < 0f) {   // past a limit: drop the overshoot
            baseLevel = target
            levelAnchorHeight = height
        }
        if (target != level) {
            level = target
            onLevelChanged(level)
        }
    }

    private fun normalizeG() {
        val n = sqrt(g[0] * g[0] + g[1] * g[1] + g[2] * g[2])
        if (n > 0.1f) {
            g[0] *= G / n; g[1] *= G / n; g[2] *= G / n
        }
    }
}
