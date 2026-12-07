package com.abroom.gesturetest.wear

import android.content.Context

/**
 * Stub used when Samsung's Health Sensor SDK (.aar) is NOT in wear/libs/.
 * Recording still works; it just records motion sensors without PPG.
 */
object PpgSources {
    fun create(@Suppress("UNUSED_PARAMETER") context: Context): PpgSource = NoPpgSource
}

private object NoPpgSource : PpgSource {
    override val unavailableReason: String = "no SDK (see README)"
    override fun start(onSample: (PpgSample) -> Unit, onStatus: (String) -> Unit) {
        onStatus(unavailableReason)
    }
    override fun stop() = Unit
}
