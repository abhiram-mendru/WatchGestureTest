package com.abroom.gesturetest.wear

import android.Manifest
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.wear.ambient.AmbientLifecycleObserver
import androidx.wear.compose.material.CompactChip
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sqrt
import org.json.JSONObject

/**
 * Listens to the gyroscope and gravity sensors ONLY while this screen is open.
 *
 *  - Motion gestures (twist / flick / swipe, their doubles, air circles) -> sent to the phone.
 *  - PUNCH / PULL (linear accelerometer) -> sent to the phone.
 *  - Poses (palm up, arm raised) -> sent to the phone.
 *  - Roller mode is ON while the arm-raised pose is held: raise your hand straight up (hold
 *    ~0.7 s) to turn it on, roll your wrist to set a 0-100 level, lower your arm to turn it off.
 *    The "Roller" chip also toggles it manually. While it's on, twists and palm-up are ignored.
 *  - Touch bezel adjusts the level any time.
 *  - LIFT mode: turn your palm up and hold still (~0.7 s) to start; raise/lower your hand to set a
 *    separate 0-100 "lift" level; turn your palm away from up to end it. Flicks and other poses
 *    are ignored while it's on.
 *  - SHAKE closes the app.
 *  - "Rec" opens recording mode: raw motion (+ PPG if available) saved to CSV for training
 *    new detectors. Gesture detection is paused while the recorder screen is open.
 */
class MainActivity : ComponentActivity(), SensorEventListener {

    companion object {
        private const val LEVEL_SEND_INTERVAL_MS = 100L
        private const val PUNCH_SUPPRESS_MS = 600L   // ignore gyro gestures right after a punch/pull
        private const val PUNCH_ENABLED = false      // punch/pull detection is off for now; set to true to re-enable
        private const val MAX_AMPLITUDE = 200   // strongest vibration
        private const val TICK_EVERY_PERCENT = 2  // buzz each time the level crosses a multiple of this
        // Roller roll ticks: same as the gentlest buzz in the app (the plain pose buzz).
        private const val ROLL_TICK_MS = 25L
        private const val ROLL_TICK_AMPLITUDE = VibrationEffect.DEFAULT_AMPLITUDE
        // Bezel and lift level ticks (every TICK_EVERY_PERCENT): the watch's default strength too.
        private const val TICK_AMPLITUDE = VibrationEffect.DEFAULT_AMPLITUDE
        // Vibration patterns (durations in ms).
        private const val SHORT_MS = 40L          // single flick / swipe
        private const val SHORTER_MS = 25L        // each pulse of a double flick / swipe
        private const val DOUBLE_GAP_MS = 70L
        private const val MEDIUM_MS = 100L        // mode on (first pulse) / auto mode end
        private const val EXTRA_SHORT_MS = 15L    // mode on (second pulse)
        private const val MODE_ON_GAP_MS = 60L
        private const val SOFT_AMPLITUDE = 150
        // Battery: close the app after this long with no gestures, poses, modes or taps.
        private const val APP_IDLE_EXIT_MS = 60_000L
        // Holding still this long ends roller / lift mode.
        private const val IDLE_END_MS = 1500L
        private const val IDLE_ROLL_DEG = 3f      // roll smaller than this counts as "still" (gyro noise)
        private const val IDLE_HEIGHT_CM = 0.6f   // hand movement smaller than this counts as "still" (~2%)
    }

    private lateinit var sensorManager: SensorManager
    private var gyroscope: Sensor? = null
    private var gravity: Sensor? = null
    private var linearAccel: Sensor? = null
    private var accelerometer: Sensor? = null
    private lateinit var sender: GestureSender
    private var vibrator: Vibrator? = null

    private val detector = GestureDetector { onGesture(it) }
    private val poseDetector = PoseDetector(onPose = { onPose(it) }, onPoseEnd = { onPoseEnd(it) })
    private val punchDetector = PunchDetector { onPunch(it) }
    private val roller = Roller(
        onLevelChanged = { level, source -> onLevelChanged(level, source) },
        onRollTick = { direction ->
            if (rollWillChange(direction)) {
                vibrator?.vibrate(VibrationEffect.createOneShot(ROLL_TICK_MS, ROLL_TICK_AMPLITUDE))
            }
        },
    )
    private val liftDimmer = LiftDimmer(
        onLevelChanged = { onLiftLevelChanged(it) },
        onExit = { setLift(false) },
    )

    private val listening = mutableStateOf(true)
    private val lastGesture = mutableStateOf("Move your wrist")
    private val status = mutableStateOf("Listening")
    private val sentCount = mutableIntStateOf(0)
    private val rollerOn = mutableStateOf(false)
    private val level = mutableIntStateOf(roller.level)
    private val selectedBulb = mutableStateOf("")   // LIFX bulb selected on the phone (circles)
    // From the phone: roll direction that can't change the selected bulb (warmth at a limit), or 0.
    @Volatile private var bulbRollBlock = 0
    private val selectedListener = MessageClient.OnMessageReceivedListener { event ->
        if (event.path == "/selected") {
            val json = JSONObject(String(event.data, Charsets.UTF_8))
            val label = json.optString("label", "")
            val mode = json.optString("mode", "")
            bulbRollBlock = if (label.isEmpty()) 0 else json.optInt("rollBlock", 0)
            selectedBulb.value =
                if (label.isEmpty()) ""
                else (if (json.optInt("position") > 0) "$label (${json.optInt("position")}/${json.optInt("count")})"
                      else "$label (${json.optInt("count")})") + (if (mode.isEmpty()) "" else " · $mode")
        }
    }
    private val liftOn = mutableStateOf(false)
    private val liftLevel = mutableIntStateOf(liftDimmer.level)

    private var levelSenderJob: Job? = null
    private var idleExitJob: Job? = null

    // ---- ambient (dim always-on) mode ----
    private val ambient = mutableStateOf(false)
    private var ambientWakeLock: PowerManager.WakeLock? = null
    private val ambientObserver by lazy {
        AmbientLifecycleObserver(this, object : AmbientLifecycleObserver.AmbientLifecycleCallback {
            override fun onEnterAmbient(ambientDetails: AmbientLifecycleObserver.AmbientDetails) {
                ambient.value = true
                // Keep the CPU awake (screen stays dim) so gestures are still detected in ambient.
                // Bounded by the idle auto-exit, plus a hard timeout as a safety net.
                ambientWakeLock?.acquire(APP_IDLE_EXIT_MS + 10_000L)
            }

            override fun onExitAmbient() {
                ambient.value = false
                releaseAmbientWakeLock()
                bumpActivity()
            }

            override fun onUpdateAmbient() = Unit
        })
    }
    private var lastSentLevel = -1
    private var lastSentLift = -1
    private var lastSentRoll = Float.NaN
    private var lastSentHeight = Float.NaN

    // Idle timeout: last time the wrist roll / hand height moved, and the value it moved to.
    private var rollerActiveAt = 0L
    private var rollerIdleRef = 0f
    private var liftActiveAt = 0L
    private var liftIdleRef = 0f
    private var lastLevelSource = "roll"
    private var lastPunchAtMs = 0L

    // ---- recording mode ----
    private val recordLabels = listOf("pinch", "double_pinch", "fist", "tap", "none")
    private lateinit var ppgSource: PpgSource
    private lateinit var recorder: Recorder
    private val recordScreen = mutableStateOf(false)
    private val recordLabelIndex = mutableIntStateOf(0)
    private val recordGuided = mutableStateOf(true)
    private val recordStatus = mutableStateOf(RecorderStatus())
    private val bodySensorsPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            startRecordingNow(usePpg = granted)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sensorManager = getSystemService(SensorManager::class.java)
        gyroscope = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        gravity = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
        linearAccel = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        vibrator = getSystemService(Vibrator::class.java)
        sender = GestureSender(applicationContext)
        ppgSource = PpgSources.create(applicationContext)
        recorder = Recorder(
            context = applicationContext,
            sensorManager = sensorManager,
            scope = lifecycleScope,
            ppg = ppgSource,
            onCue = { buzz(30) },
            onStatus = { recordStatus.value = it },
        )

        // Battery: no FLAG_KEEP_SCREEN_ON. After the normal screen timeout the watch goes to a
        // dim ambient screen instead (needs Always On Display turned on in watch settings), and
        // gesture detection keeps running there.
        ambientWakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gesturetest:ambient")
            .apply { setReferenceCounted(false) }
        lifecycle.addObserver(ambientObserver)

        setContent {
            if (recordScreen.value) {
                RecordScreen(
                    status = recordStatus.value,
                    label = recordLabels[recordLabelIndex.intValue],
                    guided = recordGuided.value,
                    ppgNote = ppgSource.unavailableReason,
                    onCycleLabel = {
                        if (!recorder.isRecording) {
                            recordLabelIndex.intValue = (recordLabelIndex.intValue + 1) % recordLabels.size
                        }
                    },
                    onToggleGuided = { if (!recorder.isRecording) recordGuided.value = !recordGuided.value },
                    onStartStop = { if (recorder.isRecording) recorder.stop() else startRecording() },
                    onMark = { recorder.mark() },
                    onBack = { closeRecorder() },
                )
                return@setContent
            }
            GestureScreen(
                gesture = lastGesture.value,
                selectedBulb = selectedBulb.value,
                status = status.value,
                sent = sentCount.intValue,
                listening = listening.value,
                rollerOn = rollerOn.value,
                level = level.intValue,
                liftOn = liftOn.value,
                liftLevel = liftLevel.intValue,
                ambient = ambient.value,
                onToggleListening = { bumpActivity(); toggleListening() },
                onToggleRoller = { bumpActivity(); setRoller(!rollerOn.value) },
                onRotary = { pixels -> bumpActivity(); roller.onRotary(pixels) },
                onOpenRecorder = { bumpActivity(); openRecorder() },
            )
        }
    }

    override fun onResume() {
        super.onResume()
        if (listening.value && !recordScreen.value) startSensors()
        Wearable.getMessageClient(this).addListener(selectedListener)
        ensureLevelSender()
        bumpActivity()
    }

    override fun onPause() {
        super.onPause()
        if (recorder.isRecording) recorder.stop()   // finish the file if the app leaves the screen
        Wearable.getMessageClient(this).removeListener(selectedListener)
        stopSensors()
        levelSenderJob?.cancel()
        releaseAmbientWakeLock()
    }

    override fun onDestroy() {
        releaseAmbientWakeLock()
        super.onDestroy()
    }

    // ---- recording mode --------------------------------------------------------------------

    private fun openRecorder() {
        stopSensors()            // gesture detection is paused while recording
        setRoller(false)
        setLift(false)
        recordStatus.value = RecorderStatus(ppgInfo = ppgSource.unavailableReason ?: "ready")
        recordScreen.value = true
    }

    private fun closeRecorder() {
        recorder.stop()
        recordScreen.value = false
        if (listening.value) startSensors()
    }

    private fun startRecording() {
        val ppgPossible = ppgSource.unavailableReason == null
        if (ppgPossible && checkSelfPermission(Manifest.permission.BODY_SENSORS) != PackageManager.PERMISSION_GRANTED) {
            bodySensorsPermission.launch(Manifest.permission.BODY_SENSORS)   // starts recording when answered
        } else {
            startRecordingNow(usePpg = ppgPossible)
        }
    }

    private fun startRecordingNow(usePpg: Boolean) {
        recorder.start(
            label = recordLabels[recordLabelIndex.intValue],
            guided = recordGuided.value,
            usePpg = usePpg && ppgSource.unavailableReason == null,
        )
    }

    // ---- sensors ---------------------------------------------------------------------------

    private fun toggleListening() {
        listening.value = !listening.value
        if (listening.value) startSensors() else stopSensors()
    }

    private fun startSensors() {
        val gyro = gyroscope
        if (gyro == null) {
            status.value = "No gyroscope found"
            return
        }
        detector.reset()
        poseDetector.reset()
        punchDetector.reset()
        // SENSOR_DELAY_GAME is roughly 50 samples per second.
        sensorManager.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME)
        gravity?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        // Raw accelerometer: fused with the gyro for the lift dimmer.
        accelerometer?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        if (PUNCH_ENABLED) {
            linearAccel?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        }
        status.value = "Listening"
    }

    private fun stopSensors() {
        sensorManager.unregisterListener(this)
        detector.reset()
        poseDetector.reset()
        punchDetector.reset()
        status.value = "Paused"
    }

    override fun onSensorChanged(event: SensorEvent) {
        val v = event.values
        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> {
                val magnitude = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
                detector.onSample(event.timestamp, v[0], v[1], v[2])
                roller.onGyro(event.timestamp, v[0])
                liftDimmer.onGyro(v[0], v[1], v[2])
                poseDetector.onGyroMagnitude(magnitude)
                punchDetector.onGyroMagnitude(magnitude)
            }
            Sensor.TYPE_ACCELEROMETER -> {
                liftDimmer.onAccel(event.timestamp, v[0], v[1], v[2])
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                punchDetector.onSample(event.timestamp, v[0], v[1], v[2])
            }
            Sensor.TYPE_GRAVITY -> {
                poseDetector.onGravity(event.timestamp, v[0], v[1], v[2])
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    // ---- events ----------------------------------------------------------------------------

    private fun onGesture(result: GestureResult) {
        val name = result.name

        // A punch/pull can also wobble the gyro; ignore gyro gestures right after one.
        if (SystemClock.elapsedRealtime() - lastPunchAtMs < PUNCH_SUPPRESS_MS) return

        // While roller or lift mode is on, the wrist/hand movement is the control:
        // ignore every flick, twist and swipe (single or double).
        if ((rollerOn.value || liftOn.value) &&
            (name.contains("FLICK") || name.contains("TWIST") || name.contains("SWIPE"))) return
        // Only DOUBLE flicks, swipes and twists count, in every mode; singles are ignored for now.
        if (name.startsWith("FLICK_") || name.startsWith("SWIPE_") || name.startsWith("TWIST_")) return

        lastGesture.value = name
        bumpActivity()
        gestureBuzz(name)

        when {
            name == "SHAKE" -> exitApp(result)
            else -> sendInBackground { sender.send(result) }
        }
    }

    private fun onPunch(result: GestureResult) {
        lastPunchAtMs = SystemClock.elapsedRealtime()
        lastGesture.value = result.name
        buzz(40)
        sendInBackground { sender.send(result) }
    }

    private fun onPose(pose: String) {
        bumpActivity()
        if (liftOn.value) return     // lifting with the palm up can pass through other poses
        if (pose == "POSE_ARM_RAISED") {
            // Arm raised = roller mode on (for as long as the arm stays up).
            sendInBackground { sender.sendEvent(pose, "pose") }
            setRoller(true)
            return
        }
        if (rollerOn.value) return   // rolling to palm-up while using the roller isn't a pose
        if (pose == "POSE_PALM_UP") {
            // Palm up = lift mode on (until the palm turns away from facing up).
            sendInBackground { sender.sendEvent(pose, "pose") }
            setLift(true)
            return
        }
        lastGesture.value = pose
        buzz(25)
        sendInBackground { sender.sendEvent(pose, "pose") }
    }

    private fun onPoseEnd(pose: String) {
        // Lowering the arm (past ~45 degrees from vertical) turns roller mode off.
        if (pose == "POSE_ARM_RAISED" && rollerOn.value) setRoller(false)
    }

    /** @param idle true when the mode ended because the hand held still (auto end). */
    private fun setLift(on: Boolean, idle: Boolean = false) {
        if (liftOn.value == on) return
        liftOn.value = on
        bumpActivity()
        if (on) ensureLevelSender()
        if (on) liftDimmer.start() else liftDimmer.stop()
        liftActiveAt = SystemClock.elapsedRealtime()
        liftIdleRef = 0f
        lastGesture.value = if (on) "Lift ON" else "Lift OFF"
        modeBuzz(on, idle)
        sendInBackground { sender.sendEvent(if (on) "LIFT_ON" else "LIFT_OFF", "mode") }
        if (!on && idle) sendInBackground { sender.sendEvent("MODE_AUTO_END", "mode") }   // phone flashes the bulb(s)
    }

    private fun onLiftLevelChanged(newLevel: Int) {
        if (newLevel / TICK_EVERY_PERCENT != liftLevel.intValue / TICK_EVERY_PERCENT) {
            vibrator?.vibrate(VibrationEffect.createOneShot(35, TICK_AMPLITUDE))
        }
        liftLevel.intValue = newLevel
        ensureLevelSender()
    }

    /** @param idle true when the mode ended because the wrist held still (auto end). */
    private fun setRoller(on: Boolean, idle: Boolean = false) {
        if (rollerOn.value == on) return
        if (on) setLift(false)   // only one continuous control at a time
        rollerOn.value = on
        bumpActivity()
        if (on) ensureLevelSender()
        roller.setActive(on)
        rollerActiveAt = SystemClock.elapsedRealtime()
        rollerIdleRef = 0f
        lastGesture.value = if (on) "Roller ON" else "Roller OFF"
        modeBuzz(on, idle)
        sendInBackground { sender.sendEvent(if (on) "ROLLER_ON" else "ROLLER_OFF", "mode") }
        if (!on && idle) sendInBackground { sender.sendEvent("MODE_AUTO_END", "mode") }   // phone flashes the bulb(s)
    }

    private fun onLevelChanged(newLevel: Int, source: String) {
        // Bezel: buzz each time the level crosses a TICK_EVERY_PERCENT mark.
        // (Wrist roll has its own gentle tick every Roller.ROLL_TICK_DEG degrees instead.)
        if (source != "roll" && newLevel / TICK_EVERY_PERCENT != level.intValue / TICK_EVERY_PERCENT) {
            vibrator?.vibrate(VibrationEffect.createOneShot(35, TICK_AMPLITUDE))
        }
        level.intValue = newLevel
        lastLevelSource = source
        if (source == "bezel") rollerActiveAt = SystemClock.elapsedRealtime()
        ensureLevelSender()
    }

    /**
     * Sends the roller and lift levels at most every 100 ms, and only when they changed.
     * Battery: the loop only runs while roller / lift mode is on or a level still needs sending,
     * then stops; anything that changes a level or turns a mode on restarts it.
     */
    private fun ensureLevelSender() {
        if (levelSenderJob?.isActive == true) return
        levelSenderJob = lifecycleScope.launch {
            while (isActive) {
                delay(LEVEL_SEND_INTERVAL_MS)
                endIdleModes()
                // Roller: level (0-100) plus the unbounded wrist roll while roller mode is on.
                val current = level.intValue
                val roll = if (rollerOn.value) roller.totalRollDeg else Float.NaN
                val rollMoved = !roll.isNaN() && (lastSentRoll.isNaN() || abs(roll - lastSentRoll) >= 0.5f)
                if (current != lastSentLevel || rollMoved) {
                    lastSentLevel = current
                    if (rollMoved) lastSentRoll = roll
                    sender.sendLevel(current, lastLevelSource, rollDeg = if (roll.isNaN()) null else roll)
                }
                if (!rollerOn.value) lastSentRoll = Float.NaN

                // Lift: level plus hand height change while lift mode is on.
                val lift = liftLevel.intValue
                val height = if (liftOn.value) liftDimmer.heightChangeCm else Float.NaN
                val heightMoved = !height.isNaN() && (lastSentHeight.isNaN() || abs(height - lastSentHeight) >= 0.2f)
                if (lift != lastSentLift || heightMoved) {
                    lastSentLift = lift
                    if (heightMoved) lastSentHeight = height
                    sender.sendLevel(lift, "lift", channel = "lift", heightCm = if (height.isNaN()) null else height)
                }
                if (!liftOn.value) lastSentHeight = Float.NaN

                val idle = !rollerOn.value && !liftOn.value &&
                    level.intValue == lastSentLevel && liftLevel.intValue == lastSentLift
                if (idle) break
            }
        }
    }

    /** Something happened: restart the 1-minute auto-exit countdown. */
    private fun bumpActivity() {
        idleExitJob?.cancel()
        idleExitJob = lifecycleScope.launch {
            while (true) {
                delay(APP_IDLE_EXIT_MS)
                // Still in use (a mode is on, or recording): check again later.
                if (rollerOn.value || liftOn.value || recordScreen.value) continue
                autoExit()
                break
            }
        }
    }

    /** No activity for APP_IDLE_EXIT_MS: close the app to save battery. */
    private fun autoExit() {
        stopSensors()
        releaseAmbientWakeLock()
        lastGesture.value = "Closing (idle)"
        vibrator?.vibrate(VibrationEffect.createOneShot(MEDIUM_MS, SOFT_AMPLITUDE))
        finishAndRemoveTask()
    }

    private fun releaseAmbientWakeLock() {
        ambientWakeLock?.let { if (it.isHeld) it.release() }
    }

    /** Should a roll tick in this (raw roll) direction buzz, i.e. will it actually change something? */
    private fun rollWillChange(direction: Int): Boolean {
        if (selectedBulb.value.isNotEmpty()) return direction != bulbRollBlock   // bulb: warmth limits
        // No bulb: the watch's own 0-100 level.
        val levelDirection = if (Roller.ROLL_DIRECTION * direction > 0) 1 else -1
        return !(roller.level >= 100 && levelDirection > 0) && !(roller.level <= 0 && levelDirection < 0)
    }

    /** Ends roller / lift mode once the wrist or hand has held still for IDLE_END_MS. */
    private fun endIdleModes() {
        val now = SystemClock.elapsedRealtime()
        if (rollerOn.value) {
            val roll = roller.totalRollDeg
            if (abs(roll - rollerIdleRef) >= IDLE_ROLL_DEG) {
                rollerIdleRef = roll
                rollerActiveAt = now
            } else if (now - rollerActiveAt >= IDLE_END_MS) {
                setRoller(false, idle = true)   // lower and raise your arm again to restart it
            }
        }
        if (liftOn.value) {
            val height = liftDimmer.heightChangeCm
            if (abs(height - liftIdleRef) >= IDLE_HEIGHT_CM) {
                liftIdleRef = height
                liftActiveAt = now
            } else if (now - liftActiveAt >= IDLE_END_MS) {
                setLift(false, idle = true)     // turn your palm away and back up to restart it
            }
        }
    }

    private fun exitApp(result: GestureResult) {
        stopSensors()   // stop detecting immediately
        lifecycleScope.launch {
            if (rollerOn.value) sender.sendEvent("ROLLER_OFF", "mode")
            sender.send(result)   // the phone still logs the SHAKE
            // Double buzz = "closing"
            vibrator?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 40, 80, 40), -1))
            finishAndRemoveTask()
        }
    }

    private fun sendInBackground(block: suspend () -> Boolean) {
        lifecycleScope.launch {
            if (block()) {
                sentCount.intValue += 1
                status.value = "Sent to phone"
            } else {
                status.value = "Phone not connected"
            }
        }
    }

    /** Single flick/swipe = one short pulse; double = two shorter pulses; other gestures unchanged. */
    private fun gestureBuzz(name: String) {
        val isFlickOrSwipe = name.contains("FLICK") || name.contains("SWIPE")
        when {
            isFlickOrSwipe && name.startsWith("DOUBLE_") -> vibrator?.vibrate(
                VibrationEffect.createWaveform(
                    longArrayOf(0, SHORTER_MS, DOUBLE_GAP_MS, SHORTER_MS),
                    intArrayOf(0, MAX_AMPLITUDE, 0, MAX_AMPLITUDE),
                    -1,
                )
            )
            isFlickOrSwipe -> vibrator?.vibrate(VibrationEffect.createOneShot(SHORT_MS, MAX_AMPLITUDE))
            else -> buzz(40)
        }
    }

    /**
     * Roller / lift mode feedback:
     *  - on: medium pulse (200) + extra-short pulse (150)
     *  - auto end (held still): one medium pulse (150)
     *  - ended by moving out of the pose: one long pulse (200), as before
     */
    private fun modeBuzz(on: Boolean, idle: Boolean) {
        vibrator?.vibrate(
            when {
                on -> VibrationEffect.createWaveform(
                    longArrayOf(0, MEDIUM_MS, MODE_ON_GAP_MS, EXTRA_SHORT_MS),
                    intArrayOf(0, MAX_AMPLITUDE, 0, SOFT_AMPLITUDE),
                    -1,
                )
                idle -> VibrationEffect.createOneShot(MEDIUM_MS, SOFT_AMPLITUDE)
                else -> VibrationEffect.createOneShot(140, MAX_AMPLITUDE)
            }
        )
    }

    private fun buzz(ms: Long) {
        vibrator?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
    }
}

/** Dim, mostly-black screen for ambient mode: few lit pixels, no buttons. Tap to wake. */
@Composable
private fun AmbientGestureScreen(
    gesture: String,
    selectedBulb: String,
    rollerOn: Boolean,
    level: Int,
    liftOn: Boolean,
    liftLevel: Int,
) {
    val dim = Color(0xFF8A8A8A)
    MaterialTheme {
        Column(
            modifier = Modifier.fillMaxSize().background(Color.Black).padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(gesture, color = dim, style = MaterialTheme.typography.caption1, textAlign = TextAlign.Center)
            if (selectedBulb.isNotEmpty()) {
                Text(selectedBulb, color = dim, style = MaterialTheme.typography.caption2, textAlign = TextAlign.Center)
            }
            Text(
                text = when {
                    liftOn -> "Lift $liftLevel%"
                    rollerOn -> "Roller $level%"
                    else -> "Listening"
                },
                color = dim,
                style = MaterialTheme.typography.caption2,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun GestureScreen(
    gesture: String,
    selectedBulb: String,
    status: String,
    sent: Int,
    listening: Boolean,
    rollerOn: Boolean,
    level: Int,
    liftOn: Boolean,
    liftLevel: Int,
    onToggleListening: () -> Unit,
    onToggleRoller: () -> Unit,
    onRotary: (Float) -> Unit,
    onOpenRecorder: () -> Unit,
    ambient: Boolean = false,
) {
    if (ambient) {
        AmbientGestureScreen(gesture, selectedBulb, rollerOn, level, liftOn, liftLevel)
        return
    }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    MaterialTheme {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .onRotaryScrollEvent { event ->
                    onRotary(event.verticalScrollPixels)
                    true
                }
                .focusRequester(focusRequester)
                .focusable()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = gesture,
                style = MaterialTheme.typography.title3,
                textAlign = TextAlign.Center,
            )
            if (selectedBulb.isNotEmpty()) {
                Text(
                    text = "💡 $selectedBulb",
                    style = MaterialTheme.typography.caption1,
                    color = Color(0xFF6EE36E),
                    textAlign = TextAlign.Center,
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = when {
                    liftOn -> "Lift $liftLevel% · raise/lower hand"
                    rollerOn -> "Roller $level% · roll + bezel"
                    else -> "Level $level% · bezel"
                },
                style = MaterialTheme.typography.caption1,
                textAlign = TextAlign.Center,
            )
            Text(
                text = "$status · sent $sent",
                style = MaterialTheme.typography.caption2,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                CompactChip(
                    onClick = onToggleListening,
                    label = { Text(if (listening) "Pause" else "Start") },
                )
                CompactChip(
                    onClick = onToggleRoller,
                    label = { Text(if (rollerOn) "Roller off" else "Roller") },
                )
            }
            Spacer(Modifier.height(4.dp))
            CompactChip(
                onClick = onOpenRecorder,
                label = { Text("Rec") },
            )
        }
    }
}

/**
 * Recording mode screen. Tap the label chip to choose what you're recording, "Cues" to toggle
 * guided buzzes, then Start. While recording, tap anywhere else on the screen to log a MARK.
 * Sessions stop automatically after 30 s.
 */
@Composable
private fun RecordScreen(
    status: RecorderStatus,
    label: String,
    guided: Boolean,
    ppgNote: String?,
    onCycleLabel: () -> Unit,
    onToggleGuided: () -> Unit,
    onStartStop: () -> Unit,
    onMark: () -> Unit,
    onBack: () -> Unit,
) {
    MaterialTheme {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(if (status.recording) Color(0xFF3A0000) else Color.Black)
                .clickable { onMark() }
                .padding(horizontal = 18.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = if (status.recording) "● REC ${status.elapsedSec}s" else "Recorder",
                style = MaterialTheme.typography.title3,
                textAlign = TextAlign.Center,
            )
            Text(
                text = "acc ${status.accHz}Hz · gyro ${status.gyroHz}Hz",
                style = MaterialTheme.typography.caption2,
                textAlign = TextAlign.Center,
            )
            Text(
                text = "ppg ${status.ppgHz}Hz · ${status.ppgInfo.ifEmpty { ppgNote ?: "ready" }}",
                style = MaterialTheme.typography.caption2,
                textAlign = TextAlign.Center,
            )
            Text(
                text = if (status.fileName.isEmpty()) "tap screen = MARK"
                       else "cues ${status.cues} · marks ${status.marks}",
                style = MaterialTheme.typography.caption2,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                CompactChip(onClick = onCycleLabel, label = { Text(label) })
                CompactChip(onClick = onToggleGuided, label = { Text(if (guided) "Cues on" else "Cues off") })
            }
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                CompactChip(onClick = onStartStop, label = { Text(if (status.recording) "Stop" else "Start") })
                CompactChip(onClick = onBack, label = { Text("Back") })
            }
        }
    }
}
