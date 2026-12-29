package com.sharedpool.dnstt.ui

import android.content.ClipData
import android.content.Intent
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sharedpool.dnstt.BuildConfig
import com.sharedpool.dnstt.core.EngineBridge
import com.sharedpool.dnstt.core.LogEntry
import com.sharedpool.dnstt.core.formatTime
import com.sharedpool.dnstt.core.messageOr
import com.sharedpool.dnstt.data.ProfileStore
import com.sharedpool.dnstt.vpn.RuntimeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val LEVELS = listOf(
    "all" to "All",
    "debug" to "Debug",
    "info" to "Info",
    "warn" to "Warn",
    "error" to "Error",
)

@Composable
fun LogsScreen(store: ProfileStore, onMessage: (String) -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val profiles by store.profiles.collectAsStateWithLifecycle()
    val activeId by store.activeProfileId.collectAsStateWithLifecycle()
    val telemetry by RuntimeState.telemetry.collectAsStateWithLifecycle()
    val activeProfile = profiles.firstOrNull { it.id == activeId } ?: profiles.firstOrNull()
    val scope = rememberCoroutineScope()

    var level by remember { mutableStateOf("all") }
    var cloneFilter by remember { mutableStateOf("") }
    var dropped by remember { mutableStateOf(0L) }
    var lastError by remember { mutableStateOf<String?>(null) }
    var exporting by remember { mutableStateOf(false) }
    val entries = remember { mutableStateListOf<LogEntry>() }

    // Poll the Go log ring incrementally while this screen is resumed. Cursors
    // reset whenever the filters change; a ring reset (seq goes backwards) is
    // detected and restarts from seq 0.
    LaunchedEffect(level, cloneFilter) {
        entries.clear()
        dropped = 0L
        lastError = null
        var afterSeq = 0L
        while (isActive) {
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                val result = withContext(Dispatchers.IO) {
                    EngineBridge.logs(level, cloneFilter, afterSeq, 500)
                }
                result.onSuccess { page ->
                    lastError = null
                    dropped = page.dropped
                    if (page.entries.isEmpty() && page.newestSeq < afterSeq) {
                        // Ring was reset (new engine start); re-read from the beginning.
                        entries.clear()
                        afterSeq = 0L
                    } else if (page.entries.isNotEmpty()) {
                        entries.addAll(page.entries)
                        afterSeq = maxOf(afterSeq, page.nextCursor, page.entries.maxOf { it.seq })
                        if (entries.size > 2000) {
                            repeat(entries.size - 2000) { entries.removeAt(0) }
                        }
                    }
                }.onFailure { lastError = it.messageOr() }
            }
            delay(1000)
        }
    }

    // Clone filter options: configured clones plus any clone IDs seen in logs
    // (for clones that were removed live while still producing log lines).
    val cloneOptions = buildList {
        add("" to "All clones")
        val known = LinkedHashSet<String>()
        activeProfile?.clones?.forEach { c ->
            if (known.add(c.id)) add(c.id to c.displayName)
        }
        entries.forEach { e ->
            if (e.cloneId.isNotBlank() && known.add(e.cloneId)) add(e.cloneId to e.cloneId)
        }
    }

    fun exportLogs() {
        if (exporting) return
        if (entries.isEmpty()) {
            onMessage("No log entries to export")
            return
        }
        scope.launch {
            exporting = true
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(context.cacheDir, "exports").apply { mkdirs() }
                    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                    val file = File(dir, "sharedpool-logs-$stamp.txt")
                    val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                    file.bufferedWriter().use { w ->
                        w.write("SharedPool DNSTT log export\n")
                        w.write("profile: ${activeProfile?.name.orEmpty()}\n")
                        w.write("level filter: $level\n")
                        w.write("clone filter: ${cloneFilter.ifBlank { "all" }}\n")
                        w.write("entries: ${entries.size}\n")
                        w.write("----\n")
                        entries.forEach { e ->
                            val clone = if (e.cloneId.isNotBlank()) " clone=${e.cloneId}" else ""
                            w.write("${ts.format(Date(e.timeMs))} [${e.level.uppercase(Locale.US)}] (${e.source}$clone) ${e.message}\n")
                        }
                    }
                    file
                }
            }
            exporting = false
            result.onSuccess { file ->
                val uri = FileProvider.getUriForFile(context, "${BuildConfig.APPLICATION_ID}.fileprovider", file)
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "SharedPool DNSTT logs")
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    clipData = ClipData.newRawUri("logs", uri)
                }
                runCatching {
                    context.startActivity(Intent.createChooser(send, "Export logs"))
                }.onFailure { onMessage("No app available to share the log file") }
            }.onFailure { onMessage("Log export failed: ${it.messageOr()}") }
        }
    }

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            SectionCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "Ring-buffer logs",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "${entries.size} loaded · ${dropped} evicted by ring" +
                                (telemetry?.logs?.count?.let { " · ring holds $it" } ?: ""),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(onClick = { exportLogs() }, enabled = !exporting) {
                        Text(if (exporting) "Exporting…" else "Export")
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    LEVELS.forEach { (value, label) ->
                        FilterChip(
                            selected = level == value,
                            onClick = { level = value },
                            label = { Text(label) },
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                Selector(
                    label = "Clone filter",
                    selectedText = cloneOptions.firstOrNull { it.first == cloneFilter }?.second ?: "All clones",
                    options = cloneOptions,
                    onSelect = { cloneFilter = it },
                )
                Text(
                    text = "Refreshes every second from the Go core. Credentials, private keys and tokens are never logged; log fields are sanitized in the core.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            lastError?.let {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Log poll failed: $it",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        val display = entries.asReversed()
        if (display.isEmpty()) {
            Column(Modifier.padding(horizontal = 16.dp)) {
                EmptyState("No log entries match the current filters yet. Connect or change a setting to generate events.")
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(display, key = { it.seq }) { entry ->
                    LogRow(entry)
                }
            }
        }
    }
}

@Composable
private fun LogRow(entry: LogEntry) {
    val color = when (entry.level.lowercase()) {
        "error" -> MaterialTheme.colorScheme.error
        "warn", "warning" -> stateColor("degraded")
        "info" -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = formatTime(entry.timeMs),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(6.dp))
            Pill(entry.level.uppercase(Locale.US), color)
            if (entry.cloneId.isNotBlank()) {
                Spacer(Modifier.width(6.dp))
                Text(
                    text = entry.cloneId,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
        Text(
            text = "[${entry.source.ifBlank { "engine" }}] ${entry.message}",
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            lineHeight = 16.sp,
        )
    }
}
