package com.abroom.gesturetest.wear

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.samsung.android.service.health.tracking.ConnectionListener
import com.samsung.android.service.health.tracking.HealthTracker
import com.samsung.android.service.health.tracking.HealthTrackerException
import com.samsung.android.service.health.tracking.HealthTrackingService
import com.samsung.android.service.health.tracking.data.DataPoint
import com.samsung.android.service.health.tracking.data.HealthTrackerType
import com.samsung.android.service.health.tracking.data.PpgType
import com.samsung.android.service.health.tracking.data.ValueKey

/**
 * Real PPG source using Samsung's Health Sensor SDK. Only compiled when the SDK's .aar is in
 * wear/libs/ (see wear/build.gradle.kts).
 *
 * Prefers PPG_ON_DEMAND (100 Hz, one reading per callback, meant for ~30 s foreground sessions);
 * falls back to PPG_CONTINUOUS (25 Hz, may arrive in batches).
 * Testing on your own watch needs the Health Platform's developer mode (see README).
 */
object PpgSources {
    fun create(context: Context): PpgSource = SamsungPpgSource(context.applicationContext)
}

private class SamsungPpgSource(private val context: Context) : PpgSource {

    override val unavailableReason: String? = null

    private var service: HealthTrackingService? = null
    private var tracker: HealthTracker? = null

    override fun start(onSample: (PpgSample) -> Unit, onStatus: (String) -> Unit) {
        stop()
        onStatus("connecting…")

        val connectionListener = object : ConnectionListener {
            override fun onConnectionSuccess() {
                val svc = service ?: return
                val supported = try {
                    svc.trackingCapability.supportHealthTrackerTypes
                } catch (e: Exception) {
                    Log.w(TAG, "capability check failed", e)
                    emptyList()
                }
                val type = when {
                    HealthTrackerType.PPG_ON_DEMAND in supported -> HealthTrackerType.PPG_ON_DEMAND
                    HealthTrackerType.PPG_CONTINUOUS in supported -> HealthTrackerType.PPG_CONTINUOUS
                    else -> {
                        onStatus("PPG not supported")
                        Log.w(TAG, "Supported trackers: $supported")
                        return
                    }
                }

                val t = try {
                    svc.getHealthTracker(type, setOf(PpgType.GREEN))
                } catch (e: Exception) {
                    onStatus("tracker error: ${e.message}")
                    return
                }
                tracker = t
                t.setEventListener(object : HealthTracker.TrackerEventListener {
                    override fun onDataReceived(list: List<DataPoint>) {
                        val now = SystemClock.elapsedRealtimeNanos()
                        for (dp in list) {
                            onSample(
                                PpgSample(
                                    arrivalElapsedNs = now,
                                    sampleTimeMs = dp.timestamp,
                                    green = dp.getValue(ValueKey.PpgSet.PPG_GREEN) ?: 0,
                                    greenStatus = dp.getValue(ValueKey.PpgSet.GREEN_STATUS) ?: 0,
                                    batchSize = list.size,
                                )
                            )
                        }
                    }

                    override fun onFlushCompleted() = Unit

                    override fun onError(error: HealthTracker.TrackerError) {
                        // PERMISSION_ERROR: allow "Physical/body sensors" for the app.
                        // SDK_POLICY_ERROR: turn on the Health Platform's developer mode.
                        onStatus("error: $error")
                    }
                })
                onStatus(if (type == HealthTrackerType.PPG_ON_DEMAND) "on-demand 100Hz" else "continuous 25Hz")
            }

            override fun onConnectionEnded() {
                onStatus("disconnected")
            }

            override fun onConnectionFailed(e: HealthTrackerException) {
                Log.w(TAG, "connection failed", e)
                onStatus("connect failed: ${e.message}")
            }
        }

        service = HealthTrackingService(connectionListener, context).also { it.connectService() }
    }

    override fun stop() {
        try {
            tracker?.unsetEventListener()
        } catch (e: Exception) {
            Log.w(TAG, "unsetEventListener failed", e)
        }
        tracker = null
        try {
            service?.disconnectService()
        } catch (e: Exception) {
            Log.w(TAG, "disconnectService failed", e)
        }
        service = null
    }

    private companion object {
        const val TAG = "SamsungPpg"
    }
}
