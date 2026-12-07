package com.abroom.gesturetest.wear

import android.Manifest
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.WindowManager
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
import androidx.wear.compose.material.CompactChip
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.sqrt
import org.json.JSONObject

/**
 * Listens to the gyroscope and gravity sensors ONLY while this screen is open.
 *
 *  - Motion gestures (twist / flick / swipe, their doubles, air circles) -> sent to the phone.
 *  - PUNCH / PULL (linear accelerometer) -> sent to the phone.
 *  - Poses (palm up, arm raised) -> sent to the phone.
 *  - Dimmer mode is ON while the arm-raised pose is held: raise your hand straight up (hold
 *    ~0.7 s) to turn it on, roll your wrist to set a 0-100 level, lower your arm to turn it off.
 *    The "Dim" chip also toggles it manually. While it's on, twists and palm-up are ignored.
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
        private const val DIMMER_SEND_INTERVAL_MS = 100L
        private const val PUNCH_SUPPRESS_MS = 600L   // ignore gyro gestures right after a punch/pull
        private const val PUNCH_ENABLED = false      // punch/pull detection is off for now; set to true to re-enable
        private const val MAX_AMPLITUDE = 200   // strongest vibration
        private const val TICK_EVERY_PERCENT = 2  // buzz each time the level crosses a multiple of this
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
    private val dimmer = TiltDimmer { level, source -> onLevelChanged(level, source) }
    private val liftDimmer = LiftDimmer(
        onLevelChanged = { onLiftLevelChanged(it) },
        onExit = { setLift(false) },
    )

    private val listening = mutableStateOf(true)
    private val lastGesture = mutableStateOf("Move your wrist")
    private val status = mutableStateOf("Listening")
    private val sentCount = mutableIntStateOf(0)
    private val dimmerOn = mutableStateOf(false)
    private val level = mutableIntStateOf(dimmer.level)
    private val selectedBulb = mutableStateOf("")   // LIFX bulb selected on the phone (circles)
    private val selectedListener = MessageClient.OnMessageReceivedListener { event ->
        if (event.path == "/selected") {
            val json = JSONObject(String(event.data, Charsets.UTF_8))
            val label = json.optString("label", "")
            selectedBulb.value =
                if (label.isEmpty()) "" else "$label (${json.optInt("position")}/${json.optInt("count")})"
        }
    }
    private val liftOn = mutableStateOf(false)
    private val liftLevel = mutableIntStateOf(liftDimmer.level)

    private var dimmerJob: Job? = null
    private var lastSentLevel = -1
    private var lastSentLift = -1
    private var lastLevelSource = "tilt"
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

        // Keep the screen on while testing so the app stays in the foreground.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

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
                dimmerOn = dimmerOn.value,
                level = level.intValue,
                liftOn = liftOn.value,
                liftLevel = liftLevel.intValue,
                onToggleListening = { toggleListening() },
                onToggleDimmer = { setDimmer(!dimmerOn.value) },
                onRotary = { pixels -> dimmer.onRotary(pixels) },
                onOpenRecorder = { openRecorder() },
            )
        }
    }

    override fun onResume() {
        super.onResume()
        if (listening.value && !recordScreen.value) startSensors()
        Wearable.getMessageClient(this).addListener(selectedListener)
        startDimmerSender()
    }

    override fun onPause() {
        super.onPause()
        if (recorder.isRecording) recorder.stop()   // finish the file if the app leaves the screen
        Wearable.getMessageClient(this).removeListener(selectedListener)
        stopSensors()
        dimmerJob?.cancel()
    }

    // ---- recording mode --------------------------------------------------------------------

    private fun openRecorder() {
        stopSensors()            // gesture detection is paused while recording
        setDimmer(false)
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
                dimmer.onGyro(event.timestamp, v[0])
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

        // In dimmer mode, rolling the wrist is the dimmer, so ignore twist gestures.
        if (dimmerOn.value && name.contains("TWIST")) return
        // In lift mode, raising/lowering the hand is the control, so ignore flick gestures.
        if (liftOn.value && name.contains("FLICK")) return

        lastGesture.value = name
        buzz(40)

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
        if (liftOn.value) return     // lifting with the palm up can pass through other poses
        if (pose == "POSE_ARM_RAISED") {
            // Arm raised = dimmer mode on (for as long as the arm stays up).
            sendInBackground { sender.sendEvent(pose, "pose") }
            setDimmer(true)
            return
        }
        if (dimmerOn.value) return   // rolling to palm-up while dimming isn't a pose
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
        // Lowering the arm (past ~45 degrees from vertical) turns dimmer mode off.
        if (pose == "POSE_ARM_RAISED" && dimmerOn.value) setDimmer(false)
    }

    private fun setLift(on: Boolean) {
        if (liftOn.value == on) return
        liftOn.value = on
        if (on) liftDimmer.start() else liftDimmer.stop()
        lastGesture.value = if (on) "Lift ON" else "Lift OFF"
        // Three short pulses = lift ON, one long pulse = OFF.
        vibrator?.vibrate(
            if (on) {
                VibrationEffect.createWaveform(
                    longArrayOf(0, 40, 60, 40, 60, 40),
                    intArrayOf(0, MAX_AMPLITUDE, 0, MAX_AMPLITUDE, 0, MAX_AMPLITUDE),
                    -1,
                )
            } else {
                VibrationEffect.createOneShot(140, MAX_AMPLITUDE)
            }
        )
        sendInBackground { sender.sendEvent(if (on) "LIFT_ON" else "LIFT_OFF", "mode") }
    }

    private fun onLiftLevelChanged(newLevel: Int) {
        if (newLevel / TICK_EVERY_PERCENT != liftLevel.intValue / TICK_EVERY_PERCENT) {
            vibrator?.vibrate(VibrationEffect.createOneShot(35, MAX_AMPLITUDE))
        }
        liftLevel.intValue = newLevel
    }

    private fun setDimmer(on: Boolean) {
        if (dimmerOn.value == on) return
        if (on) setLift(false)   // only one continuous control at a time
        dimmerOn.value = on
        dimmer.setTiltEnabled(on)
        lastGesture.value = if (on) "Dimmer ON" else "Dimmer OFF"
        // Strong feedback: two pulses = ON, one long pulse = OFF.
        vibrator?.vibrate(
            if (on) {
                VibrationEffect.createWaveform(
                    longArrayOf(0, 60, 80, 60), intArrayOf(0, MAX_AMPLITUDE, 0, MAX_AMPLITUDE), -1
                )
            } else {
                VibrationEffect.createOneShot(140, MAX_AMPLITUDE)
            }
        )
        sendInBackground { sender.sendEvent(if (on) "DIMMER_ON" else "DIMMER_OFF", "mode") }
    }

    private fun onLevelChanged(newLevel: Int, source: String) {
        // Buzz each time the level crosses a 4% mark (0, 4, 8, ... 100).
        if (newLevel / TICK_EVERY_PERCENT != level.intValue / TICK_EVERY_PERCENT) {
            vibrator?.vibrate(VibrationEffect.createOneShot(35, MAX_AMPLITUDE))
        }
        level.intValue = newLevel
        lastLevelSource = source
    }

    /** Sends the dimmer level at most every 100 ms, and only when it changed. */
    private fun startDimmerSender() {
        dimmerJob?.cancel()
        dimmerJob = lifecycleScope.launch {
            while (isActive) {
                delay(DIMMER_SEND_INTERVAL_MS)
                val current = level.intValue
                if (current != lastSentLevel) {
                    lastSentLevel = current
                    sender.sendDimmer(current, lastLevelSource)
                }
                val lift = liftLevel.intValue
                if (lift != lastSentLift) {
                    lastSentLift = lift
                    sender.sendDimmer(lift, "lift", channel = "lift")
                }
            }
        }
    }

    private fun exitApp(result: GestureResult) {
        stopSensors()   // stop detecting immediately
        lifecycleScope.launch {
            if (dimmerOn.value) sender.sendEvent("DIMMER_OFF", "mode")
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

    private fun buzz(ms: Long) {
        vibrator?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
    }
}

@Composable
private fun GestureScreen(
    gesture: String,
    selectedBulb: String,
    status: String,
    sent: Int,
    listening: Boolean,
    dimmerOn: Boolean,
    level: Int,
    liftOn: Boolean,
    liftLevel: Int,
    onToggleListening: () -> Unit,
    onToggleDimmer: () -> Unit,
    onRotary: (Float) -> Unit,
    onOpenRecorder: () -> Unit,
) {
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
                    dimmerOn -> "Dimmer $level% · tilt + bezel"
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
                    onClick = onToggleDimmer,
                    label = { Text(if (dimmerOn) "Dim off" else "Dim") },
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
