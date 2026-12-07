package com.abroom.gesturetest.mobile

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class GestureEntry(
    val receivedAt: Long,
    val gesture: String,
    val details: String,
    val approxLatencyMs: Long?,
)

data class DimmerState(
    val level: Int? = null,      // null until the watch sends its first level
    val source: String = "",
    val active: Boolean = false, // true while dimmer mode (tilt) is on
    val updatedAt: Long = 0L,
)

/** In-memory state shared by the listener service and the screen (cleared when the app process ends). */
object GestureLog {
    private const val MAX_ENTRIES = 300

    private val _entries = MutableStateFlow<List<GestureEntry>>(emptyList())
    val entries: StateFlow<List<GestureEntry>> = _entries.asStateFlow()

    private val _dimmer = MutableStateFlow(DimmerState())
    val dimmer: StateFlow<DimmerState> = _dimmer.asStateFlow()

    /** Second level, set by raising/lowering the hand with the palm up. */
    private val _lift = MutableStateFlow(DimmerState())
    val lift: StateFlow<DimmerState> = _lift.asStateFlow()

    private fun flowFor(channel: String) = if (channel == "lift") _lift else _dimmer

    fun add(entry: GestureEntry) {
        _entries.update { (listOf(entry) + it).take(MAX_ENTRIES) }
    }

    fun setDimmerLevel(level: Int, source: String, at: Long, channel: String = "dimmer") {
        flowFor(channel).update { it.copy(level = level, source = source, updatedAt = at) }
    }

    fun setDimmerActive(active: Boolean, channel: String = "dimmer") {
        flowFor(channel).update { it.copy(active = active) }
    }

    fun clear() {
        _entries.value = emptyList()
    }
}
