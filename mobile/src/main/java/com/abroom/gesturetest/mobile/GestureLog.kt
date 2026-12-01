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

/** In-memory log shared by the listener service and the screen (cleared when the app process ends). */
object GestureLog {
    private const val MAX_ENTRIES = 300

    private val _entries = MutableStateFlow<List<GestureEntry>>(emptyList())
    val entries: StateFlow<List<GestureEntry>> = _entries.asStateFlow()

    fun add(entry: GestureEntry) {
        _entries.update { (listOf(entry) + it).take(MAX_ENTRIES) }
    }

    fun clear() {
        _entries.value = emptyList()
    }
}
