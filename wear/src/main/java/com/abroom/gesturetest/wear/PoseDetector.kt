package com.abroom.gesturetest.wear

/**
 * Detects held poses from the gravity sensor (m/s^2, device axes as in GestureDetector).
 *
 *  POSE_PALM_UP    : watch face pointing down (palm up), gravity along -Z
 *  POSE_ARM_RAISED : hand pointing up (forearm vertical), gravity along +X
 *                    (left wrist, buttons toward the hand; on the other wrist this may be -X)
 *
 * A pose fires once after being held fairly still for HOLD_NS, and can fire again only after
 * you leave the pose. Leaving a pose that fired (past ~45 degrees) calls onPoseEnd.
 */
class PoseDetector(
    private val onPose: (String) -> Unit,
    private val onPoseEnd: (String) -> Unit = {},
) {

    companion object {
        const val ENTER = 8.5f          // ~30 degrees from the target direction (9.81 * cos 30)
        const val EXIT = 6.9f           // ~45 degrees: leaving the pose re-arms it
        const val HOLD_NS = 700_000_000L
        const val STILL_RAD_S = 1.0f    // gyro magnitude below this counts as "holding still"
    }

    private enum class Pose(val label: String) { PALM_UP("POSE_PALM_UP"), ARM_RAISED("POSE_ARM_RAISED") }

    private var candidate: Pose? = null
    private var candidateSinceNs = 0L
    private val fired = mutableSetOf<Pose>()
    private var lastGyroMagnitude = 0f

    fun onGyroMagnitude(magnitude: Float) {
        lastGyroMagnitude = magnitude
    }

    fun reset() {
        candidate = null
        fired.clear()
    }

    fun onGravity(timestampNs: Long, gx: Float, gy: Float, gz: Float) {
        // Re-arm poses we've clearly left.
        if (Pose.PALM_UP in fired && -gz < EXIT) {
            fired.remove(Pose.PALM_UP)
            onPoseEnd(Pose.PALM_UP.label)
        }
        if (Pose.ARM_RAISED in fired && gx < EXIT) {
            fired.remove(Pose.ARM_RAISED)
            onPoseEnd(Pose.ARM_RAISED.label)
        }

        val current = when {
            -gz >= ENTER -> Pose.PALM_UP
            gx >= ENTER -> Pose.ARM_RAISED
            else -> null
        }

        if (current == null || current in fired || lastGyroMagnitude > STILL_RAD_S) {
            if (current != candidate || lastGyroMagnitude > STILL_RAD_S) candidate = null
            return
        }

        if (current != candidate) {
            candidate = current
            candidateSinceNs = timestampNs
            return
        }

        if (timestampNs - candidateSinceNs >= HOLD_NS) {
            fired.add(current)
            candidate = null
            onPose(current.label)
        }
    }
}
