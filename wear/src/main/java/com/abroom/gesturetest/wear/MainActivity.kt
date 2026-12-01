package com.abroom.gesturetest.wear

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.wear.compose.material.CompactChip
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import kotlinx.coroutines.launch

/**
 * Listens to the gyroscope ONLY while this screen is open (onResume -> onPause),
 * detects gestures, buzzes, and sends the gesture name to the phone.
 */
class MainActivity : ComponentActivity(), SensorEventListener {

    private lateinit var sensorManager: SensorManager
    private var gyroscope: Sensor? = null
    private lateinit var sender: GestureSender
    private var vibrator: Vibrator? = null

    private val detector = GestureDetector { onGesture(it) }

    private val listening = mutableStateOf(true)
    private val lastGesture = mutableStateOf("Move your wrist")
    private val status = mutableStateOf("Listening")
    private val sentCount = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sensorManager = getSystemService(SensorManager::class.java)
        gyroscope = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        vibrator = getSystemService(Vibrator::class.java)
        sender = GestureSender(applicationContext)

        // Keep the screen on while testing so the app stays in the foreground.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setContent {
            GestureScreen(
                gesture = lastGesture.value,
                status = status.value,
                sent = sentCount.intValue,
                listening = listening.value,
                onToggle = { toggleListening() },
            )
        }
    }

    override fun onResume() {
        super.onResume()
        if (listening.value) startSensor()
    }

    override fun onPause() {
        super.onPause()
        stopSensor()
    }

    private fun toggleListening() {
        listening.value = !listening.value
        if (listening.value) startSensor() else stopSensor()
    }

    private fun startSensor() {
        val gyro = gyroscope
        if (gyro == null) {
            status.value = "No gyroscope found"
            return
        }
        detector.reset()
        // SENSOR_DELAY_GAME is roughly 50 samples per second.
        sensorManager.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME)
        status.value = "Listening"
    }

    private fun stopSensor() {
        sensorManager.unregisterListener(this)
        detector.reset()
        status.value = "Paused"
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_GYROSCOPE) {
            detector.onSample(event.timestamp, event.values[0], event.values[1], event.values[2])
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun onGesture(result: GestureResult) {
        lastGesture.value = result.name
        vibrator?.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE))

        // SHAKE closes the app (double knock opens it).
        val isExit = result.name == "SHAKE"
        if (isExit) stopSensor()   // stop detecting immediately

        lifecycleScope.launch {
            val ok = sender.send(result)   // the phone still logs the SHAKE
            if (ok) {
                sentCount.intValue += 1
                status.value = "Sent to phone"
            } else {
                status.value = "Phone not connected"
            }
            if (isExit) {
                // Double buzz = "closing"
                vibrator?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 40, 80, 40), -1))
                finishAndRemoveTask()
            }
        }
    }
}

@Composable
private fun GestureScreen(
    gesture: String,
    status: String,
    sent: Int,
    listening: Boolean,
    onToggle: () -> Unit,
) {
    MaterialTheme {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = gesture,
                style = MaterialTheme.typography.title3,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = status,
                style = MaterialTheme.typography.caption1,
                textAlign = TextAlign.Center,
            )
            Text(
                text = "Sent: $sent",
                style = MaterialTheme.typography.caption2,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(10.dp))
            CompactChip(
                onClick = onToggle,
                label = { Text(if (listening) "Pause" else "Start") },
            )
        }
    }
}
