package com.abroom.gesturetest.wear

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Records raw sensor data to CSV for building/training gesture detectors (e.g. pinch).
 *
 * File: <app external files>/recordings/session_<yyyyMMdd_HHmmss>_<label>.csv  (+ a .json summary)
 * Columns: t_ns,stream,v1,v2,v3,note
 *   acc   : accelerometer incl. gravity (m/s^2)    v1..v3 = x,y,z      t_ns = sensor timestamp
 *   gyro  : gyroscope (rad/s)                      v1..v3 = x,y,z      t_ns = sensor timestamp
 *   ppg   : raw green PPG                          v1 = value, v2 = status, v3 = SDK time (ms),
 *                                                  note = batch=<n>,   t_ns = arrival time
 *   event : START / STOP / CUE_<label> / MARK / PPG_STATUS:<text>      t_ns = when it happened
 * All t_ns values use the same clock (SystemClock.elapsedRealtimeNanos).
 *
 * Guided mode: after 2 s, the watch buzzes every 3-5 s (random) and logs CUE_<label>;
 * do the gesture right after each buzz. Note the buzz itself shows up in the accelerometer
 * for ~50 ms after each CUE. Tapping the screen logs MARK.
 */
class Recorder(
    private val context: Context,
    private val sensorManager: SensorManager,
    private val scope: CoroutineScope,
    private val ppg: PpgSource,
    private val onCue: () -> Unit,
    private val onStatus: (RecorderStatus) -> Unit,
) : SensorEventListener {

    companion object {
        const val DEFAULT_DURATION_SEC = 30      // PPG on-demand is meant for ~30 s sessions
        const val FIRST_CUE_DELAY_MS = 2_000L
        const val CUE_MIN_GAP_MS = 3_000L
        const val CUE_MAX_GAP_MS = 5_000L
        private const val FLUSH_INTERVAL_MS = 250L
    }

    var isRecording = false
        private set

    @Volatile private var queue = ConcurrentLinkedQueue<String>()   // new one per session
    private val writerLock = Any()
    private val accCount = AtomicInteger()
    private val gyroCount = AtomicInteger()
    private val ppgCount = AtomicInteger()
    private val ppgMaxBatch = AtomicInteger()

    private var thread: HandlerThread? = null
    private val jobs = mutableListOf<Job>()
    private var writer: BufferedWriter? = null
    private var file: File? = null

    private var label = ""
    private var guided = false
    private var usePpg = false
    private var durationSec = DEFAULT_DURATION_SEC
    private var startElapsedNs = 0L
    private var startWallMs = 0L
    private var cues = 0
    private var marks = 0
    @Volatile private var ppgInfo = "off"

    fun start(label: String, guided: Boolean, usePpg: Boolean, durationSec: Int = DEFAULT_DURATION_SEC) {
        if (isRecording) return
        this.label = label
        this.guided = guided
        this.usePpg = usePpg
        this.durationSec = durationSec
        cues = 0
        marks = 0
        accCount.set(0); gyroCount.set(0); ppgCount.set(0); ppgMaxBatch.set(0)
        val q = ConcurrentLinkedQueue<String>()
        queue = q

        val dir = File(context.getExternalFilesDir(null), "recordings").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val f = File(dir, "session_${stamp}_$label.csv")
        file = f
        val w = f.bufferedWriter().also { it.write("t_ns,stream,v1,v2,v3,note\n") }
        writer = w

        isRecording = true
        startElapsedNs = SystemClock.elapsedRealtimeNanos()
        startWallMs = System.currentTimeMillis()
        event("START", "label=$label guided=$guided")

        // Motion sensors as fast as allowed, delivered on a background thread.
        val t = HandlerThread("recorder-sensors").also { it.start() }
        thread = t
        val handler = Handler(t.looper)
        sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST, handler)
        }
        sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST, handler)
        }

        if (usePpg) {
            ppg.start(
                onSample = { s ->
                    ppgCount.incrementAndGet()
                    ppgMaxBatch.accumulateAndGet(s.batchSize) { a, b -> maxOf(a, b) }
                    queue.add("${s.arrivalElapsedNs},ppg,${s.green},${s.greenStatus},${s.sampleTimeMs},batch=${s.batchSize}")
                },
                onStatus = { msg ->
                    ppgInfo = msg
                    event("PPG_STATUS", msg)
                },
            )
        } else {
            ppgInfo = ppg.unavailableReason ?: "off (no permission)"
        }

        // Write to disk in the background.
        jobs += scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(FLUSH_INTERVAL_MS)
                drain(q, w)
            }
        }

        // Status once per second, and auto-stop at the end of the session.
        jobs += scope.launch {
            var lastAcc = 0; var lastGyro = 0; var lastPpg = 0
            while (isActive) {
                delay(1_000)
                val acc = accCount.get(); val gyro = gyroCount.get(); val p = ppgCount.get()
                val elapsed = ((SystemClock.elapsedRealtimeNanos() - startElapsedNs) / 1_000_000_000L).toInt()
                onStatus(status(elapsed, acc - lastAcc, gyro - lastGyro, p - lastPpg))
                lastAcc = acc; lastGyro = gyro; lastPpg = p
                if (elapsed >= durationSec) stop()
            }
        }

        if (guided) {
            jobs += scope.launch {
                delay(FIRST_CUE_DELAY_MS)
                while (isActive) {
                    event("CUE_$label")
                    cues++
                    onCue()
                    delay(Random.nextLong(CUE_MIN_GAP_MS, CUE_MAX_GAP_MS + 1))
                }
            }
        }

        onStatus(status(0, 0, 0, 0))
    }

    /** Logs a MARK event (e.g. "I just did the gesture"). */
    fun mark() {
        if (!isRecording) return
        marks++
        event("MARK")
    }

    fun stop() {
        if (!isRecording) return
        isRecording = false
        jobs.forEach { it.cancel() }
        jobs.clear()
        sensorManager.unregisterListener(this)
        thread?.quitSafely()
        thread = null
        if (usePpg) ppg.stop()
        event("STOP")

        val elapsedSec = (SystemClock.elapsedRealtimeNanos() - startElapsedNs) / 1e9
        val f = file
        val q = queue
        val w = writer
        writer = null
        val meta = JSONObject()
            .put("label", label)
            .put("guided", guided)
            .put("plannedDurationSec", durationSec)
            .put("actualDurationSec", elapsedSec)
            .put("startWallTime", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date(startWallMs)))
            .put("startElapsedNs", startElapsedNs)
            .put("accSamples", accCount.get())
            .put("gyroSamples", gyroCount.get())
            .put("ppgSamples", ppgCount.get())
            .put("accHzAvg", accCount.get() / elapsedSec)
            .put("gyroHzAvg", gyroCount.get() / elapsedSec)
            .put("ppgHzAvg", ppgCount.get() / elapsedSec)
            .put("ppgMaxBatch", ppgMaxBatch.get())
            .put("ppgStatus", ppgInfo)
            .put("cues", cues)
            .put("marks", marks)
            .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("accSensor", sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.name ?: "none")
            .put("gyroSensor", sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.name ?: "none")
            .put("wearing", "assumed left wrist, buttons toward the hand")

        scope.launch(Dispatchers.IO) {
            if (w != null) {
                drain(q, w)
                synchronized(writerLock) { w.close() }
            }
            if (f != null) File(f.parentFile, f.nameWithoutExtension + ".json").writeText(meta.toString(2))
        }

        onStatus(
            RecorderStatus(
                recording = false,
                elapsedSec = elapsedSec.toInt(),
                accHz = 0, gyroHz = 0, ppgHz = 0,
                cues = cues, marks = marks,
                ppgInfo = ppgInfo,
                fileName = f?.name ?: "",
            )
        )
    }

    override fun onSensorChanged(event: SensorEvent) {
        val v = event.values
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                accCount.incrementAndGet()
                queue.add("${event.timestamp},acc,${v[0]},${v[1]},${v[2]},")
            }
            Sensor.TYPE_GYROSCOPE -> {
                gyroCount.incrementAndGet()
                queue.add("${event.timestamp},gyro,${v[0]},${v[1]},${v[2]},")
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun event(name: String, note: String = "") {
        val clean = note.replace(',', ';').replace('\n', ' ')
        val text = if (clean.isEmpty()) name else "$name:$clean"
        queue.add("${SystemClock.elapsedRealtimeNanos()},event,,,,$text")
    }

    private fun drain(q: ConcurrentLinkedQueue<String>, w: BufferedWriter) {
        synchronized(writerLock) {
            while (true) {
                val line = q.poll() ?: break
                w.write(line)
                w.write("\n")
            }
            w.flush()
        }
    }

    private fun status(elapsed: Int, accHz: Int, gyroHz: Int, ppgHz: Int) = RecorderStatus(
        recording = isRecording,
        elapsedSec = elapsed,
        accHz = accHz, gyroHz = gyroHz, ppgHz = ppgHz,
        cues = cues, marks = marks,
        ppgInfo = ppgInfo,
        fileName = file?.name ?: "",
    )
}

data class RecorderStatus(
    val recording: Boolean = false,
    val elapsedSec: Int = 0,
    val accHz: Int = 0,
    val gyroHz: Int = 0,
    val ppgHz: Int = 0,
    val cues: Int = 0,
    val marks: Int = 0,
    val ppgInfo: String = "",
    val fileName: String = "",
)
