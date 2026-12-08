package com.abroom.gesturetest.mobile

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.TextButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        BulbSelector.init(this)
        setContent {
            val colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            MaterialTheme(colorScheme = colors) {
                Surface(Modifier.fillMaxSize()) {
                    GestureLogScreen()
                }
            }
        }
    }
}

private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

@Composable
private fun GestureLogScreen() {
    val entries by GestureLog.entries.collectAsState()
    val roller by GestureLog.roller.collectAsState()
    val lift by GestureLog.lift.collectAsState()
    val selection by BulbSelector.state.collectAsState()
    val context = LocalContext.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(16.dp),
    ) {
        Text("Watch gestures", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Open Gesture Test on your watch. Gestures, poses, and the roller and lift levels show up here. Nothing else happens yet.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.height(12.dp))

        SelectorCard(
            sel = selection,
            onPrev = { BulbSelector.previous(context) },
            onNext = { BulbSelector.next(context) },
            onRelease = { BulbSelector.release(context) },
            onRefresh = { BulbSelector.refresh(context) },
        )
        Spacer(Modifier.height(8.dp))
        LevelCard(roller, title = "Roller", modeName = "roller mode")
        Spacer(Modifier.height(8.dp))
        LevelCard(lift, title = "Lift", modeName = "palm-up mode")
        Spacer(Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val counts = entries.groupingBy { it.gesture }.eachCount()
                .entries.sortedByDescending { it.value }
                .joinToString("  ·  ") { "${it.key} ×${it.value}" }
            Text(
                text = if (counts.isEmpty()) "No gestures yet" else counts,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(onClick = { GestureLog.clear() }) { Text("Clear") }
        }
        Spacer(Modifier.height(8.dp))

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(entries) { entry -> GestureRow(entry) }
        }
    }
}

/** LIFX bulb selection: circle CW/CCW on the watch, or these buttons. */
@Composable
private fun SelectorCard(
    sel: SelectorState,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onRelease: () -> Unit,
    onRefresh: () -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = sel.focus?.let { "Bulb: ${it.label}" } ?: "Bulb: none",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = if (sel.selected != null) "${sel.index + 1} of ${sel.lights.size}"
                           else "${sel.lights.size} online",
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            sel.focus?.let { f ->
                val values = if (f.mode == BulbMode.COLOR) "hue ${f.hue.toInt()}°" else "${f.kelvin} K"
                Text(
                    text = "${f.mode.name.lowercase()} mode · $values · ${(f.brightness * 100).toInt()}%" +
                        (if (f.adjusted) "" else " · (green = selected)") +
                        (if (sel.link.isNotEmpty()) " · via ${sel.link}" else ""),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            val status = when {
                sel.busy -> "Working…"
                sel.message.isNotEmpty() -> sel.message
                else -> "Circle CW/CCW on the watch to pick a bulb"
            }
            Text(status, style = MaterialTheme.typography.bodySmall)
            sel.error?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (sel.lights.isNotEmpty()) {
                Text(
                    text = sel.lights.joinToString("  ·  ") { l ->
                        if (sel.focus?.ids?.contains(l.id) == true) "[${l.label}]" else l.label
                    },
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onPrev, enabled = !sel.busy) { Text("◀ Prev") }
                TextButton(onClick = onNext, enabled = !sel.busy) { Text("Next ▶") }
                TextButton(onClick = onRelease, enabled = !sel.busy) { Text("Release") }
                TextButton(onClick = onRefresh, enabled = !sel.busy) { Text("Refresh") }
            }
        }
    }
}

@Composable
private fun LevelCard(level: LevelState, title: String, modeName: String) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = level.level?.let { "$title $it%" } ?: "$title —",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = if (level.active) "$modeName ON" else "$modeName off",
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(
                progress = { (level.level ?: 0) / 100f },
                modifier = Modifier.fillMaxWidth(),
            )
            if (level.source.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "last change: ${level.source} · ${timeFormat.format(Date(level.updatedAt))}",
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }
}

@Composable
private fun GestureRow(entry: GestureEntry) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(entry.gesture, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(timeFormat.format(Date(entry.receivedAt)), style = MaterialTheme.typography.labelSmall)
            }
            Text(entry.details, style = MaterialTheme.typography.bodySmall)
            entry.approxLatencyMs?.let {
                Text("~$it ms watch → phone", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}
