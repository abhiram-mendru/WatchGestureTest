package com.abroom.gesturetest.wear

/**
 * Raw optical (PPG) data source used by the recorder.
 *
 * The real implementation (src/ppg) uses Samsung's Health Sensor SDK and is compiled only when
 * the SDK's .aar is in wear/libs/. Otherwise a stub (src/noppg) is used and recording works
 * without PPG. See README > Recording mode.
 */
interface PpgSource {
    /** Why PPG can't be used, or null if it's available to try. */
    val unavailableReason: String?

    /**
     * @param onSample called for every PPG reading (may be on the main thread).
     * @param onStatus human-readable status/errors (connected, mode, errors).
     */
    fun start(onSample: (PpgSample) -> Unit, onStatus: (String) -> Unit)

    fun stop()
}

data class PpgSample(
    val arrivalElapsedNs: Long,   // SystemClock.elapsedRealtimeNanos() when the app received it
    val sampleTimeMs: Long,       // the SDK's own timestamp for the reading (ms)
    val green: Int,               // raw green-LED ADC value
    val greenStatus: Int,         // 0 = normal, -1 = error / higher-priority sensor running
    val batchSize: Int,           // how many readings arrived together (1 = real time)
)
