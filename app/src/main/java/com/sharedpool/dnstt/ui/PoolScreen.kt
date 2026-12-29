package com.sharedpool.dnstt.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sharedpool.dnstt.core.CoreActions
import com.sharedpool.dnstt.core.EngineBridge
import com.sharedpool.dnstt.core.PoolSettings
import com.sharedpool.dnstt.core.PoolSnapshot
import com.sharedpool.dnstt.core.ResolverConfig
import com.sharedpool.dnstt.core.ResolverState
import com.sharedpool.dnstt.core.arr
import com.sharedpool.dnstt.core.formatClock
import com.sharedpool.dnstt.core.formatRtt
import com.sharedpool.dnstt.core.formatScore
import com.sharedpool.dnstt.core.formatTime
import com.sharedpool.dnstt.core.int
import com.sharedpool.dnstt.core.messageOr
import com.sharedpool.dnstt.core.obj
import com.sharedpool.dnstt.core.objectList
import com.sharedpool.dnstt.core.str
import com.sharedpool.dnstt.core.strategyLabel
import com.sharedpool.dnstt.data.Profile
import com.sharedpool.dnstt.data.ProfileIds
import com.sharedpool.dnstt.data.ProfileMerge
import com.sharedpool.dnstt.data.ProfileStore
import com.sharedpool.dnstt.vpn.RuntimeState
import com.sharedpool.dnstt.vpn.VpnPhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale

@Composable
fun PoolScreen(store: ProfileStore, onMessage: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val profiles by store.profiles.collectAsStateWithLifecycle()
    val activeId by store.activeProfileId.collectAsStateWithLifecycle()
    val telemetry by RuntimeState.telemetry.collectAsStateWithLifecycle()
    val runtime by RuntimeState.runtime.collectAsStateWithLifecycle()
    val activeProfile = profiles.firstOrNull { it.id == activeId } ?: profiles.firstOrNull()

    val live = runtime.phase == VpnPhase.RUNNING && telemetry?.running == true
    val snapshot: PoolSnapshot = if (live && telemetry != null) {
        telemetry!!.pool
    } else {
        offlineSnapshot(activeProfile)
    }

    var busy by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Pair<String, ResolverConfig>?>(null) }
    var deleting by remember { mutableStateOf<ResolverState?>(null) }
    var exportText by remember { mutableStateOf<String?>(null) }
    var importOpen by remember { mutableStateOf(false) }

    fun copyToClipboard(label: String, text: String) {
        val cm = context.getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    fun runLiveAction(request: JSONObject, successMessage: String) {
        if (busy) return
        scope.launch {
            busy = true
            val result = withContext(Dispatchers.IO) { CoreActions.poolAction(store, request) }
            busy = false
            result.onSuccess { onMessage(successMessage) }
                .onFailure { onMessage("Pool action failed: ${it.messageOr()}") }
        }
    }

    fun saveResolver(originalId: String, cfg: ResolverConfig) {
        val addr = cfg.addr.trim()
        val suffix = cfg.domainSuffix.trim().lowercase().trimEnd('.')
        val weight = cfg.weight
        val addrError = validateResolverAddr(addr)
        if (addrError != null) {
            onMessage(addrError)
            return
        }
        if (suffix.isNotEmpty() && !suffix.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }) {
            onMessage("Domain suffix may contain only letters, digits, dots, hyphens and underscores.")
            return
        }
        if (!weight.isFinite() || weight <= 0.0 || weight > 100.0) {
            onMessage("Weight must be greater than 0 and at most 100.")
            return
        }
        val cleaned = cfg.copy(addr = addr, domainSuffix = suffix, weight = weight)
        if (originalId.isBlank()) {
            if (!live) {
                val current = activeProfile?.resolvers.orEmpty()
                if (current.any { ProfileMerge.resolverKey(it) == ProfileMerge.resolverKey(cleaned) }) {
                    onMessage("A resolver with this address and domain suffix already exists.")
                    return
                }
                val id = ProfileIds.newResolverId(current.map { it.id }.toSet())
                store.updateResolvers { it + cleaned.copy(id = id) }
                onMessage("Resolver added to profile")
            } else {
                val req = JSONObject()
                    .put("action", "add")
                    .put("resolver", cleaned.copy(id = "").toJson(includeId = false))
                runLiveAction(req, "Resolver added and probing")
            }
        } else {
            val withId = cleaned.copy(id = originalId)
            if (!live) {
                store.updateResolvers { list -> list.map { if (it.id == originalId) withId else it } }
                onMessage("Resolver updated in profile")
            } else {
                val req = JSONObject()
                    .put("action", "update")
                    .put("id", originalId)
                    .put("resolver", withId.toJson())
                runLiveAction(req, "Resolver updated")
            }
        }
        editing = null
    }

    fun removeResolver(state: ResolverState) {
        deleting = null
        if (!live) {
            store.updateResolvers { list -> list.filterNot { it.id == state.id } }
            onMessage("Resolver removed from profile")
        } else {
            runLiveAction(JSONObject().put("action", "remove").put("id", state.id), "Resolver removed")
        }
    }

    fun exportPool() {
        if (busy) return
        scope.launch {
            busy = true
            val result = withContext(Dispatchers.IO) {
                if (live) EngineBridge.exportPool()
                else Result.success(snapshot.toExportJson().toString(2))
            }
            busy = false
            result.onSuccess { text ->
                exportText = text
                copyToClipboard("pool-export", text)
                onMessage("Pool document exported to clipboard")
            }.onFailure { onMessage("Export failed: ${it.messageOr()}") }
        }
    }

    fun importPool(text: String, merge: Boolean) {
        if (busy) return
        scope.launch {
            busy = true
            val result = withContext(Dispatchers.IO) {
                if (live) {
                    runCatching {
                        EngineBridge.importPool(text, merge).getOrThrow()
                        val snap = EngineBridge.poolAction(JSONObject().put("action", "snapshot")).getOrThrow()
                        store.syncActivePool(snap)
                        Unit
                    }
                } else {
                    importOffline(store, activeProfile, text, merge)
                }
            }
            busy = false
            result.onSuccess {
                importOpen = false
                onMessage(if (merge) "Pool merged" else "Pool replaced")
            }.onFailure { onMessage("Import failed: ${it.messageOr()}") }
        }
    }

    val healthy = snapshot.resolvers.count { it.state == "healthy" }
    val degraded = snapshot.resolvers.count { it.state == "degraded" }
    val quarantined = snapshot.resolvers.count { it.state == "quarantined" }
    val probing = snapshot.resolvers.count { it.state == "probing" }
    val idle = snapshot.resolvers.count { it.state !in setOf("healthy", "degraded", "quarantined", "probing") }

    LazyColumn(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(title = "Shared resolver pool") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Pill(if (live) "Live" else "Offline preview", if (live) stateColor("connected") else stateColor("idle"))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "${snapshot.resolvers.size} resolvers · ${strategyLabel(snapshot.settings.strategy)}",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Pill("$healthy healthy", stateColor("healthy"))
                    Pill("$degraded degraded", stateColor("degraded"))
                    Pill("$quarantined quarantined", stateColor("quarantined"))
                    if (probing > 0) Pill("$probing probing", stateColor("probing"))
                    if (idle > 0) Pill("$idle idle", stateColor("idle"))
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "Duplication: ${if (snapshot.settings.duplication) "on" else "off"} · cap ${snapshot.settings.duplicationQps} qps / burst ${snapshot.settings.duplicationBurst} · query timeout ${snapshot.settings.queryTimeoutMs} ms · backoff ${snapshot.settings.backoffBaseMs}–${snapshot.settings.backoffMaxMs} ms (jitter ${snapshot.settings.backoffJitter})",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!live) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "Offline mode: showing the resolvers configured in the active profile. Connect to see live state, EWMA/capacity, error counters and to quarantine or probe resolvers.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { editing = "" to ResolverConfig(weight = 1.0) },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    ) { Text("Add") }
                    OutlinedButton(
                        onClick = { importOpen = true },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    ) { Text("Import") }
                    OutlinedButton(
                        onClick = { exportPool() },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    ) { Text("Export") }
                }
            }
        }

        if (snapshot.resolvers.isEmpty()) {
            item {
                SectionCard {
                    EmptyState(
                        "No resolvers yet. Add at least one recursive resolver (for example 1.1.1.1:53 or 9.9.9.9:53) to carry dnstt queries. Different resolvers can use different domain suffixes."
                    )
                }
            }
        }

        items(snapshot.resolvers) { resolver ->
            ResolverCard(
                resolver = resolver,
                live = live,
                busy = busy,
                onQuarantine = {
                    runLiveAction(
                        JSONObject()
                            .put("action", "quarantine")
                            .put("id", resolver.id)
                            .put("durationMs", 60_000L),
                        "Resolver ${resolver.id} quarantined for 1 minute",
                    )
                },
                onReset = {
                    runLiveAction(
                        JSONObject().put("action", "reset").put("id", resolver.id),
                        "Resolver ${resolver.id} reset; probing resumes",
                    )
                },
                onEdit = { editing = resolver.id to resolver.toConfig() },
                onDelete = { deleting = resolver },
            )
        }
        item { Spacer(Modifier.height(8.dp)) }
    }

    editing?.let { (originalId, initial) ->
        ResolverEditDialog(
            initial = initial,
            isNew = originalId.isBlank(),
            onSave = { cfg -> saveResolver(originalId, cfg) },
            onDismiss = { editing = null },
        )
    }

    deleting?.let { resolver ->
        ConfirmDialog(
            title = "Remove resolver?",
            text = "Remove ${resolver.addr} (${resolver.id}) from the shared pool? Clones will route around it.",
            confirmLabel = "Remove",
            destructive = true,
            onConfirm = { removeResolver(resolver) },
            onDismiss = { deleting = null },
        )
    }

    exportText?.let { text ->
        AlertDialog(
            onDismissRequest = { exportText = null },
            title = { Text("Pool export") },
            text = {
                Column {
                    Text(
                        "Portable JSON with settings, resolvers and health state. Already copied to the clipboard.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(8.dp))
                    SelectionContainer {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 300.dp),
                        ) {
                            item { MonoText(text) }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    copyToClipboard("pool-export", text)
                    onMessage("Copied to clipboard")
                    exportText = null
                }) { Text("Copy & close") }
            },
            dismissButton = { TextButton(onClick = { exportText = null }) { Text("Close") } },
        )
    }

    if (importOpen) {
        PoolImportDialog(
            onDismiss = { importOpen = false },
            readClipboard = {
                val cm = context.getSystemService(ClipboardManager::class.java)
                cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
            },
            onImport = { text, merge -> importPool(text, merge) },
        )
    }
}

private fun offlineSnapshot(profile: Profile?): PoolSnapshot {
    val settings = profile?.pool ?: PoolSettings()
    val initial = settings.initialRttMs.takeIf { it > 0.0 } ?: 180.0
    val resolvers = profile?.resolvers.orEmpty().map { r ->
        ResolverState(
            id = r.id,
            addr = r.addr,
            domainSuffix = r.domainSuffix,
            state = "idle",
            ewmaRttMs = initial,
            weight = if (r.weight > 0.0) r.weight else 1.0,
            capacityQps = 0.0,
        )
    }
    return PoolSnapshot(settings = settings, resolvers = resolvers, updatedMs = profile?.updatedAtMs ?: 0L)
}

private fun validateResolverAddr(addr: String): String? {
    if (addr.isBlank()) return "Resolver address is required (host:port)."
    val idx = addr.lastIndexOf(':')
    if (idx <= 0 || idx == addr.length - 1) return "Resolver address must be host:port (for example 1.1.1.1:53)."
    val host = addr.substring(0, idx)
    val port = addr.substring(idx + 1).toIntOrNull()
    if (port == null || port !in 1..65535) return "Resolver port must be between 1 and 65535."
    if (host.any { it.isWhitespace() || it == '/' || it == '\\' }) return "Resolver host contains invalid characters."
    return null
}

private fun importOffline(store: ProfileStore, profile: Profile?, text: String, merge: Boolean): Result<Unit> =
    runCatching {
        val root = JSONObject(text)
        val version = root.int("version", 0)
        if (version > 1) error("Pool document version $version is newer than supported version 1.")
        val importedStates = root.arr("resolvers").objectList().map { ResolverState.fromJson(it) }
        if (importedStates.isEmpty()) error("Pool import contains no resolvers.")
        val importedConfigs = importedStates.map { it.toConfig() }
        importedConfigs.forEach { cfg ->
            validateResolverAddr(cfg.addr.trim())?.let { error(it) }
            if (cfg.domainSuffix.isNotBlank() && !cfg.domainSuffix.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }) {
                error("Imported resolver ${cfg.addr} has an invalid domain suffix.")
            }
        }
        val importedSettings = root.obj("settings")?.let { PoolSettings.fromJson(it) }
        val baseResolvers = if (merge) profile?.resolvers.orEmpty() else emptyList()
        val baseSettings = if (merge) profile?.pool ?: PoolSettings() else PoolSettings()
        val usedIds = baseResolvers.map { it.id }.filter { it.isNotBlank() }.toMutableSet()
        val seen = baseResolvers.map { ProfileMerge.resolverKey(it) }.toMutableSet()
        val result = baseResolvers.toMutableList()
        importedConfigs.forEach { cfg ->
            val key = ProfileMerge.resolverKey(cfg)
            if (merge && key in seen) return@forEach
            var id = cfg.id
            if (id.isBlank() || id in usedIds) id = ProfileIds.newResolverId(usedIds)
            usedIds.add(id)
            seen.add(key)
            result.add(cfg.copy(id = id, domainSuffix = cfg.domainSuffix.trim().lowercase().trimEnd('.')))
        }
        if (result.isEmpty()) error("No resolvers would remain after import.")
        store.updateActive { p ->
            p.copy(
                pool = importedSettings ?: baseSettings,
                resolvers = result,
            )
        } ?: error("No active profile to import into.")
        Unit
    }

@Composable
private fun ResolverCard(
    resolver: ResolverState,
    live: Boolean,
    busy: Boolean,
    onQuarantine: () -> Unit,
    onReset: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val color = stateColor(resolver.state)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusDot(color)
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    MonoText(resolver.id.ifBlank { "(no id)" }, size = 12)
                    Text(
                        text = resolver.addr + if (resolver.domainSuffix.isNotBlank()) "  ·  .${resolver.domainSuffix}" else "",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Pill(stateLabel(resolver.state), color)
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                LabeledValue("EWMA RTT", formatRtt(resolver.ewmaRttMs))
                LabeledValue("Last RTT", formatRtt(resolver.lastRttMs))
                LabeledValue("Score", formatScore(resolver.score))
                LabeledValue("Weight", String.format(Locale.US, "%.2f", resolver.weight))
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                LabeledValue(
                    "Capacity",
                    if (resolver.capacityQps > 0.0) String.format(Locale.US, "%.1f qps", resolver.capacityQps) else "—",
                )
                LabeledValue("In flight", resolver.inFlight.toString())
                LabeledValue("Last used", formatTime(resolver.lastUsedMs))
                LabeledValue("Cooldown", if (resolver.cooldownRemainingMs > 0) formatClock(resolver.cooldownRemainingMs) else "—")
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = "ok ${resolver.successes} · fail ${resolver.failures} · timeout ${resolver.timeouts} · refused ${resolver.refused} · servfail ${resolver.servfail}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "streaks: timeout ${resolver.timeoutStreak} · failure ${resolver.failStreak}" +
                    if (resolver.quarantineUntilMs > 0) " · quarantined until ${formatTime(resolver.quarantineUntilMs)}" else "",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (resolver.state == "quarantined" && resolver.cooldownRemainingMs > 0) {
                Text(
                    text = "Excluded from dispatch · half-open probe in ${formatClock(resolver.cooldownRemainingMs)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = stateColor("degraded"),
                )
            }
            if (resolver.lastError.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = resolver.lastError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (live) {
                    TextButton(onClick = onQuarantine, enabled = !busy) { Text("Quarantine 1m") }
                    TextButton(onClick = onReset, enabled = !busy) { Text("Reset") }
                }
                TextButton(onClick = onEdit, enabled = !busy) { Text("Edit") }
                TextButton(onClick = onDelete, enabled = !busy) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun ResolverEditDialog(
    initial: ResolverConfig,
    isNew: Boolean,
    onSave: (ResolverConfig) -> Unit,
    onDismiss: () -> Unit,
) {
    var addr by remember { mutableStateOf(initial.addr) }
    var suffix by remember { mutableStateOf(initial.domainSuffix) }
    var weightText by remember { mutableStateOf(initial.weight.toString()) }
    var localError by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isNew) "Add resolver" else "Edit resolver") },
        text = {
            Column {
                if (!isNew) {
                    MonoText(initial.id)
                    Spacer(Modifier.height(8.dp))
                }
                OutlinedTextField(
                    value = addr,
                    onValueChange = { addr = it },
                    label = { Text("Address (host:port)") },
                    placeholder = { Text("1.1.1.1:53") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = suffix,
                    onValueChange = { suffix = it },
                    label = { Text("Domain suffix (optional)") },
                    supportingText = { Text("Only route clone zones ending in this suffix through this resolver.") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = weightText,
                    onValueChange = { weightText = it },
                    label = { Text("Weight") },
                    supportingText = { Text("Relative selection weight for weighted routing / score.") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                localError?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val weight = weightText.trim().replace(',', '.').toDoubleOrNull()
                if (weight == null || !weight.isFinite() || weight <= 0.0) {
                    localError = "Weight must be a number greater than 0."
                    return@TextButton
                }
                localError = null
                onSave(initial.copy(addr = addr, domainSuffix = suffix, weight = weight))
            }) { Text(if (isNew) "Add" else "Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun PoolImportDialog(
    onDismiss: () -> Unit,
    readClipboard: () -> String,
    onImport: (String, Boolean) -> Unit,
) {
    var text by remember { mutableStateOf("") }
    var merge by remember { mutableStateOf(true) }
    var localError by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Import pool") },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it; localError = null },
                    label = { Text("Pool JSON") },
                    placeholder = { Text("Paste an exported pool document…") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 140.dp, max = 220.dp),
                    maxLines = 10,
                )
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = merge, onCheckedChange = { merge = it })
                    Text("Merge with existing resolvers", modifier = Modifier.weight(1f))
                    TextButton(onClick = {
                        val clip = readClipboard()
                        if (clip.isNotBlank()) text = clip
                    }) { Text("Paste") }
                }
                Text(
                    text = if (merge) {
                        "Existing resolvers are kept; new endpoints are appended and imported settings replace pool policy."
                    } else {
                        "Existing resolvers are replaced by the imported list. Import is atomic: invalid documents change nothing."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                localError?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (text.isBlank()) {
                    localError = "Paste a pool document first."
                    return@TextButton
                }
                onImport(text, merge)
            }) { Text("Import") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
