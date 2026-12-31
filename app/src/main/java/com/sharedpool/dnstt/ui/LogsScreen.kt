package com.sharedpool.dnstt.ui

import android.content.ClipData
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
import com.sharedpool.dnstt.ui.theme.LocalSpColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val LEVEL_OPTIONS = listOf(
    "all" to "All",
    "debug" to "Debug",
    "info" to "Info",
    "warn" to "Warn",
    "error" to "Error",
)

@Composable
fun LogsScreen(store: ProfileStore, onMessage: (String) -> Unit) {
    val sc = LocalSpColors.current
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val profiles by store.profiles.collectAsStateWithLifecycle()
    val activeId by store.activeProfileId.collectAsStateWithLifecycle()
    val activeProfile = profiles.firstOrNull { it.id == activeId } ?: profiles.firstOrNull()
    val scope = rememberCoroutineScope()

    var level by remember { mutableStateOf("all") }
    var cloneFilter by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var paused by remember { mutableStateOf(false) }
    val pausedState = rememberUpdatedState(paused)
    var dropped by remember { mutableStateOf(0L) }
    var lastError by remember { mutableStateOf<String?>(null) }
    var exporting by remember { mutableStateOf(false) }
    val entries = remember { mutableStateListOf<LogEntry>() }

    // Incremental poll of the Go log ring while resumed. Filters reset the
    // cursor; a ring reset (seq goes backwards) restarts from seq 0.
    LaunchedEffect(level, cloneFilter) {
        entries.clear()
        dropped = 0L
        lastError = null
        var afterSeq = 0L
        while (isActive) {
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !pausedState.value) {
                val result = withContext(Dispatchers.IO) {
                    EngineBridge.logs(level, cloneFilter, afterSeq, 500)
                }
                result.onSuccess { page ->
                    lastError = null
                    dropped = page.dropped
                    if (page.entries.isEmpty() && page.newestSeq < afterSeq) {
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

    val q = query.trim().lowercase()
    val display = entries.asReversed().filter { e ->
        q.isEmpty() ||
            e.message.lowercase().contains(q) ||
            e.source.lowercase().contains(q) ||
            e.cloneId.lowercase().contains(q)
    }
    val warns = entries.count { it.level.equals("warn", ignoreCase = true) || it.level.equals("warning", ignoreCase = true) }
    val errors = entries.count { it.level.equals("error", ignoreCase = true) }

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            PageHeader(
                title = "Logs",
                subtitle = "${entries.size} lines · $warns warn · $errors error · ${dropped} evicted",
            ) {
                SpButton(
                    text = if (paused) "Resume" else "Pause",
                    onClick = { paused = !paused },
                    small = true,
                )
                SpButton(
                    text = if (exporting) "Exporting…" else "Export",
                    onClick = { exportLogs() },
                    enabled = !exporting,
                    small = true,
                    variant = SpButtonVariant.Primary,
                )
            }
            Spacer(Modifier.height(8.dp))
            FilterChipsRow(
                options = LEVEL_OPTIONS,
                selected = level,
                onSelect = { level = it },
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SpTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = "Search logs…",
                    modifier = Modifier.weight(1f),
                )
                SpChip(
                    text = cloneOptions.firstOrNull { it.first == cloneFilter }?.second ?: "All clones",
                    color = if (cloneFilter.isBlank()) sc.muted else sc.accentHi,
                    modifier = Modifier.padding(start = 2.dp),
                )
            }
            Spacer(Modifier.height(6.dp))
            FilterChipsRow(
                options = cloneOptions,
                selected = cloneFilter,
                onSelect = { cloneFilter = it },
            )
            lastError?.let {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Log poll failed: $it",
                    color = sc.red,
                    fontSize = 11.5.sp,
                )
            }
        }

        if (display.isEmpty()) {
            Column(Modifier.padding(horizontal = 14.dp)) {
                SpNote(
                    if (entries.isEmpty()) "No log entries yet. Connect or change a setting to generate events."
                    else "No matching logs."
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(start = 14.dp, end = 14.dp, bottom = 14.dp),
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
    val sc = LocalSpColors.current
    val levelColor = when (entry.level.lowercase()) {
        "error" -> sc.red
        "warn", "warning" -> sc.amber
        "info" -> sc.blue
        else -> sc.faint
    }
    Column(
        Modifier
            .fillMaxWidth()
            .background(sc.surface, RoundedCornerShape(10.dp))
            .border(1.dp, sc.border, RoundedCornerShape(10.dp))
            .padding(horizontal = 9.dp, vertical = 7.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = formatTime(entry.timeMs),
                color = sc.faint,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.5.sp,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = entry.level.uppercase(Locale.US),
                color = levelColor,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = entry.source.ifBlank { "engine" },
                color = sc.muted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (entry.cloneId.isNotBlank()) {
                Spacer(Modifier.width(6.dp))
                Text(
                    text = entry.cloneId,
                    color = sc.faint,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            text = entry.message,
            color = sc.text,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            lineHeight = 15.sp,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}
