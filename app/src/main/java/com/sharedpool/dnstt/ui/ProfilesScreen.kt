package com.sharedpool.dnstt.ui

import com.sharedpool.dnstt.data.ProfileTransfer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sharedpool.dnstt.core.CloneConfig
import com.sharedpool.dnstt.core.CloneStatus
import com.sharedpool.dnstt.core.CoreActions
import com.sharedpool.dnstt.core.SshConfig
import com.sharedpool.dnstt.core.UdpgwConfig
import com.sharedpool.dnstt.core.formatBytes
import com.sharedpool.dnstt.core.messageOr
import com.sharedpool.dnstt.core.strategyLabel
import com.sharedpool.dnstt.data.Profile
import com.sharedpool.dnstt.data.ProfileIds
import com.sharedpool.dnstt.data.ProfileMerge
import com.sharedpool.dnstt.data.ProfileStore
import com.sharedpool.dnstt.data.TunSettings
import com.sharedpool.dnstt.ui.theme.LocalSpColors
import com.sharedpool.dnstt.vpn.RuntimeState
import com.sharedpool.dnstt.vpn.VpnPhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfilesScreen(
    store: ProfileStore,
    onSwitchProfile: (String) -> Unit,
    onMessage: (String) -> Unit,
) {
    val profiles by store.profiles.collectAsStateWithLifecycle()
    val activeId by store.activeProfileId.collectAsStateWithLifecycle()
    val runtime by RuntimeState.runtime.collectAsStateWithLifecycle()
    val telemetry by RuntimeState.telemetry.collectAsStateWithLifecycle()
    val activeProfile = profiles.firstOrNull { it.id == activeId } ?: profiles.firstOrNull()
    val scope = rememberCoroutineScope()

    val liveStatuses: Map<String, CloneStatus> =
        if (runtime.phase == VpnPhase.RUNNING && telemetry?.running == true) {
            telemetry!!.clones.associateBy { it.id }
        } else {
            emptyMap()
        }

    var editorDraft by remember { mutableStateOf<CloneConfig?>(null) }
    var editorIsNew by remember { mutableStateOf(true) }
    var deletingClone by remember { mutableStateOf<CloneConfig?>(null) }
    var newProfileOpen by remember { mutableStateOf(false) }
    var renameProfile by remember { mutableStateOf<Profile?>(null) }
    var deleteProfile by remember { mutableStateOf<Profile?>(null) }
    var mergeOpen by remember { mutableStateOf(false) }
    var exportWarning by remember { mutableStateOf<Profile?>(null) }
    var pickerOpen by remember { mutableStateOf(false) }
    var showPubkey by remember { mutableStateOf(false) }
    var showPass by remember { mutableStateOf(false) }
    val sc = LocalSpColors.current
    // Saveable: the system file picker can recreate the activity.
    var exportId by rememberSaveable { mutableStateOf("") }
    val context = LocalContext.current

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        val source = store.profileById(exportId)
        if (uri == null || source == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val out = context.contentResolver.openOutputStream(uri, "wt")
                        ?: error("cannot open the file")
                    out.use { it.write(ProfileTransfer.encode(source).toByteArray()) }
                }
            }
            result.onSuccess { onMessage("Exported ${source.name}") }
                .onFailure { onMessage("Export failed: ${it.messageOr()}") }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val input = context.contentResolver.openInputStream(uri) ?: error("cannot open the file")
                    val text = input.use { ProfileTransfer.readLimited(it) }
                    store.importProfile(ProfileTransfer.decode(text))
                }
            }
            result.onSuccess { onMessage("Imported ${it.name}. Tap Use to activate it.") }
                .onFailure { onMessage("Import failed: ${it.messageOr()}") }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ------------------------------------------------------------------
        // Profiles
        // ------------------------------------------------------------------
        item {
            PageHeader(title = "Profiles", subtitle = "Reusable dnstt + SSH endpoints") {
                SpButton("Import", onClick = { importLauncher.launch(arrayOf("*/*")) }, small = true)
                SpButton(
                    text = "New",
                    onClick = { newProfileOpen = true },
                    small = true,
                    variant = SpButtonVariant.Primary,
                    leadingIcon = Icons.Filled.Add,
                )
            }
        }
        item {
            Column {
                Eyebrow("Active profile")
                Spacer(Modifier.height(6.dp))
                SpCard(padding = 12, onClick = { pickerOpen = true }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = activeProfile?.name ?: "No profile",
                                    color = sc.text,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (activeProfile != null) SpChip("active", sc.accentHi)
                            }
                            Text(
                                text = activeProfile?.let { p ->
                                    val domain = p.clones.firstOrNull()?.domain?.takeIf { it.isNotBlank() } ?: "no domain"
                                    "$domain · ${p.clones.size} clone(s) · ${p.resolvers.size} resolver(s)"
                                } ?: "—",
                                color = sc.muted,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                        Text("▾", color = sc.muted, fontSize = 16.sp)
                    }
                }
            }
        }

        if (activeProfile == null) {
            item { SpNote("No profiles available.") }
        } else {
            item {
                val profile = activeProfile
                SpCard {
                    CardHeader(title = profile.name) {
                        SpChip("active", sc.accentHi)
                    }
                    val first = profile.clones.firstOrNull()
                    if (first == null) {
                        SpNote("No clones yet. Add a clone with its dnstt domain, server public key and SSH endpoint. Credentials stay in app-private storage and are never logged.")
                    } else {
                        Eyebrow("DNSTT Endpoint")
                        KvRow(
                            label = "Domain",
                            value = first.domain.ifBlank { "—" },
                            mono = true,
                            trailing = if (first.domain.isNotBlank()) {
                                { CopyButton(first.domain, { onMessage("Copied: $it") }) }
                            } else null,
                        )
                        KvRow(
                            label = "Public key",
                            value = if (showPubkey) first.publicKey else "••••••••••••",
                            mono = true,
                            trailing = {
                                LinkButton(if (showPubkey) "Hide" else "Show", onClick = { showPubkey = !showPubkey })
                            },
                        )
                        Spacer(Modifier.height(6.dp))
                        Eyebrow("SSH")
                        KvRow(label = "Host", value = first.ssh.addr.ifBlank { "—" }, mono = true)
                        KvRow(label = "User", value = first.ssh.user.ifBlank { "—" }, mono = true)
                        KvRow(
                            label = "Password",
                            value = if (showPass) first.ssh.password.ifBlank { "key auth" } else "••••••••••••",
                            mono = true,
                            trailing = {
                                LinkButton(if (showPass) "Hide" else "Show", onClick = { showPass = !showPass })
                            },
                        )
                        Spacer(Modifier.height(6.dp))
                        Eyebrow("UDP gateway")
                        KvRow(label = "udpgw", value = "${first.udpgw.host}:${first.udpgw.port}", mono = true)
                        if (profile.clones.size > 1) {
                            Text(
                                text = "Edit endpoints per clone below (${profile.clones.size} clones in this profile).",
                                color = sc.muted,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(top = 8.dp),
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        SpButton("Rename", onClick = { renameProfile = profile }, small = true)
                        SpButton(
                            text = "Duplicate",
                            onClick = {
                                scope.launch {
                                    val copied = withContext(Dispatchers.IO) {
                                        store.createProfile("${profile.name} copy".take(60), copyFrom = profile)
                                    }
                                    onMessage("Duplicated as ${copied.name}")
                                }
                            },
                            small = true,
                        )
                        SpButton("Merge…", onClick = { mergeOpen = true }, small = true)
                        SpButton("Export", onClick = { exportWarning = profile }, small = true)
                        SpButton(
                            text = "Delete",
                            onClick = {
                                if (profile.id == activeId && runtime.active) {
                                    onMessage("Disconnect or switch to another profile before deleting the active connected profile.")
                                } else {
                                    deleteProfile = profile
                                }
                            },
                            small = true,
                            variant = SpButtonVariant.Danger,
                        )
                    }
                }
            }
        }

        // ------------------------------------------------------------------
        // Clones in the active profile
        // ------------------------------------------------------------------
        val profile = activeProfile
        if (profile == null) {
            item { EmptyState("No profiles available.") }
        } else {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "Clones in ${profile.name}",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "${profile.clones.size} configured · each clone is an isolated dnstt + SSH path sharing one resolver pool",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = {
                        val id = ProfileIds.newCloneId(profile.clones.map { it.id }.toSet())
                        editorIsNew = true
                        editorDraft = CloneConfig(
                            id = id,
                            udpgw = UdpgwConfig(
                                host = profile.tun.udpgwHost,
                                port = profile.tun.udpgwPort,
                            ),
                        )
                    }) { Text("Add clone") }
                }
            }
            if (profile.clones.isEmpty()) {
                item {
                    SectionCard {
                        EmptyState(
                            "No clones yet. Add a clone with its dnstt domain, server public key and SSH endpoint. Credentials stay in app-private storage and are never logged. While connected, adding, editing or removing a clone never restarts healthy siblings."
                        )
                    }
                }
            }
            items(profile.clones, key = { it.id }) { clone ->
                CloneCard(
                    clone = clone,
                    status = liveStatuses[clone.id],
                    live = runtime.phase == VpnPhase.RUNNING,
                    onEdit = {
                        editorIsNew = false
                        editorDraft = clone
                    },
                    onDuplicate = {
                        val copy = clone.copy(
                            id = ProfileIds.newCloneId(profile.clones.map { it.id }.toSet()),
                            name = "${clone.displayName.take(60)} copy",
                            source = "",
                        )
                        scope.launch {
                            val result = withContext(Dispatchers.IO) { CoreActions.saveClone(store, copy) }
                            result.onSuccess { onMessage("Duplicated as ${it.displayName}") }
                                .onFailure { onMessage("Could not duplicate clone: ${it.messageOr()}") }
                        }
                    },
                    onDelete = { deletingClone = clone },
                )
            }
            item {
                Text(
                    text = "Live edits: while connected, a changed clone is started and swapped in before its old instance is stopped; sibling clones and the shared pool are untouched. Renaming keeps the existing connection.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }
        item { Spacer(Modifier.height(8.dp)) }
    }

    if (pickerOpen) {
        ModalBottomSheet(
            onDismissRequest = { pickerOpen = false },
            containerColor = sc.surface,
            contentColor = sc.text,
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 24.dp)
            ) {
                Text(
                    text = "Select Profile",
                    color = sc.text,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                profiles.forEach { p ->
                    val isActive = p.id == activeId
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (isActive) sc.accentSoft else sc.surface)
                            .clickable {
                                pickerOpen = false
                                if (p.id != activeId) {
                                    onSwitchProfile(p.id)
                                    if (runtime.active) onMessage("Reconnecting with ${p.name}…")
                                    else onMessage("Active profile: ${p.name}")
                                }
                            }
                            .padding(horizontal = 12.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = p.name,
                                    color = if (isActive) sc.accentHi else sc.text,
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (isActive) SpChip("active", sc.accentHi)
                            }
                            Text(
                                text = "${p.clones.firstOrNull()?.domain?.ifBlank { "no domain" } ?: "no clones"} · ${p.clones.size} clone(s) · ${p.resolvers.size} resolver(s)",
                                color = sc.muted,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (isActive) StatusDot(sc.green, 7)
                    }
                }
            }
        }
    }

    editorDraft?.let { draft ->
        CloneEditorDialog(
            draft = draft,
            isNew = editorIsNew,
            store = store,
            onSaved = { saved ->
                editorDraft = null
                onMessage(if (editorIsNew) "Clone ${saved.displayName} added" else "Clone ${saved.displayName} saved")
            },
            onDismiss = { editorDraft = null },
        )
    }

    deletingClone?.let { clone ->
        ConfirmDialog(
            title = "Remove clone?",
            text = "Remove ${clone.displayName} (${clone.domain})? If connected, only this clone stops; sibling clones keep running.",
            confirmLabel = "Remove",
            destructive = true,
            onConfirm = {
                deletingClone = null
                scope.launch {
                    val result = withContext(Dispatchers.IO) { CoreActions.removeClone(store, clone.id) }
                    result.onSuccess { onMessage("Clone ${clone.displayName} removed") }
                        .onFailure { onMessage("Could not remove clone: ${it.messageOr()}") }
                }
            },
            onDismiss = { deletingClone = null },
        )
    }

    exportWarning?.let { profile ->
        ConfirmDialog(
            title = "Export profile?",
            text = "The file will contain SSH passwords and private keys in plain text. Only share it with people you trust.",
            confirmLabel = "Export",
            onConfirm = {
                exportWarning = null
                exportId = profile.id
                val safeName = profile.name.replace(Regex("[^A-Za-z0-9_-]+"), "-").trim('-').ifBlank { "profile" }
                exportLauncher.launch("$safeName.json")
            },
            onDismiss = { exportWarning = null },
        )
    }

    if (newProfileOpen) {
        TextInputDialog(
            title = "New profile",
            label = "Profile name",
            confirmLabel = "Create",
            onConfirm = { name ->
                newProfileOpen = false
                val created = store.createProfile(name)
                onMessage("Created profile ${created.name}")
            },
            onDismiss = { newProfileOpen = false },
        )
    }

    renameProfile?.let { profile ->
        TextInputDialog(
            title = "Rename profile",
            label = "Profile name",
            initial = profile.name,
            confirmLabel = "Rename",
            onConfirm = { name ->
                renameProfile = null
                val renamed = store.renameProfile(profile.id, name)
                if (renamed != null) onMessage("Renamed to ${renamed.name}")
                else onMessage("Profile name cannot be empty")
            },
            onDismiss = { renameProfile = null },
        )
    }

    deleteProfile?.let { profile ->
        ConfirmDialog(
            title = "Delete profile?",
            text = "Delete \"${profile.name}\" with ${profile.clones.size} clone(s) and ${profile.resolvers.size} resolver(s)? This cannot be undone.",
            confirmLabel = "Delete",
            destructive = true,
            onConfirm = {
                deleteProfile = null
                val ok = store.deleteProfile(profile.id)
                onMessage(if (ok) "Profile deleted" else "The last profile cannot be deleted")
            },
            onDismiss = { deleteProfile = null },
        )
    }

    if (mergeOpen) {
        MergeProfilesDialog(
            profiles = profiles,
            activeId = activeId,
            onDismiss = { mergeOpen = false },
            onMerge = { target, source, counts ->
                scope.launch {
                    val merged = withContext(Dispatchers.IO) {
                        val result = ProfileMerge.merge(target, source, counts)
                        store.save(result)
                    }
                    mergeOpen = false
                    val added = merged.clones.size - target.clones.size
                    onMessage("Merged $added clone(s) from ${source.name} into ${merged.name}. Reconnect if ${merged.name} is active.")
                }
            },
        )
    }
}

@Composable
private fun ProfileCard(
    profile: Profile,
    isActive: Boolean,
    onUse: () -> Unit,
    onRename: () -> Unit,
    onExport: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(Modifier.width(265.dp)) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = profile.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (isActive) Pill("Active", stateColor("connected"))
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = "${profile.clones.size} clones · ${profile.resolvers.size} resolvers",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "Strategy: ${strategyLabel(profile.pool.strategy)} · MTU ${profile.tun.mtu}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!isActive) TextButton(onClick = onUse) { Text("Use") }
                TextButton(onClick = onRename) { Text("Rename") }
                TextButton(onClick = onExport) { Text("Export") }
                TextButton(onClick = onDuplicate) { Text("Duplicate") }
                TextButton(onClick = onDelete) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun CloneCard(
    clone: CloneConfig,
    status: CloneStatus?,
    live: Boolean,
    onEdit: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
) {
    val state = status?.state ?: "idle"
    val color = stateColor(state)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusDot(color)
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = clone.displayName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${clone.domain} → ${clone.ssh.addr}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Pill(if (status != null) stateLabel(state) else "Configured", color)
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                LabeledValue("SSH user", clone.ssh.user.ifBlank { "—" })
                LabeledValue("UDPGW", "${clone.udpgw.host}:${clone.udpgw.port}")
                LabeledValue(
                    "Host key",
                    when {
                        clone.ssh.hostKeySha256.isNotBlank() -> "SHA-256 pinned"
                        clone.ssh.hostKeyAuthorizedKey.isNotBlank() -> "authorized_keys pinned"
                        clone.ssh.allowInsecureHostKey -> "insecure (allowed)"
                        else -> "not pinned"
                    },
                )
            }
            if (clone.source.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Merged from ${clone.source}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (status != null) {
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                    LabeledValue("Last resolver", status.lastResolver.ifBlank { "—" })
                    LabeledValue("MTU", if (status.tunnelMtu > 0) status.tunnelMtu.toString() else "—")
                    LabeledValue("Reconnects", status.reconnects.toString())
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "↑ ${formatBytes(status.txBytes)}   ↓ ${formatBytes(status.rxBytes)}   ·   ${status.activeStreams} streams",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (status.lastError.isNotBlank()) {
                    Text(
                        text = status.lastError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            } else if (live) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Waiting for this clone to register with the running core…",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onEdit) { Text("Edit") }
                TextButton(onClick = onDuplicate) { Text("Duplicate") }
                TextButton(onClick = onDelete) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun MergeProfilesDialog(
    profiles: List<Profile>,
    activeId: String,
    onDismiss: () -> Unit,
    onMerge: (target: Profile, source: Profile, counts: Map<String, Int>) -> Unit,
) {
    var targetId by remember { mutableStateOf(profiles.firstOrNull { it.id == activeId }?.id ?: profiles.firstOrNull()?.id.orEmpty()) }
    var sourceId by remember {
        mutableStateOf(profiles.firstOrNull { it.id != (profiles.firstOrNull { p -> p.id == activeId }?.id ?: "") }?.id.orEmpty())
    }
    val counts = remember { mutableStateMapOf<String, Int>() }
    val target = profiles.firstOrNull { it.id == targetId }
    val source = profiles.firstOrNull { it.id == sourceId }

    fun resetCountsFor(src: Profile?) {
        counts.clear()
        src?.clones?.forEach { counts[it.id] = 1 }
    }
    // Initialise counts for the initial source selection once.
    remember(sourceId) {
        if (counts.isEmpty() && source != null) source.clones.forEach { counts[it.id] = 1 }
        sourceId
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Merge profiles") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text = "Copy clones from a source profile into a target profile. Set how many copies of each source clone to add (0 skips it). Resolvers are appended and deduplicated; the target's routing and TUN settings are kept.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(10.dp))
                Selector(
                    label = "Target profile",
                    selectedText = target?.name ?: "Select…",
                    options = profiles.map { it.id to it.name },
                    onSelect = { targetId = it },
                )
                Spacer(Modifier.height(8.dp))
                Selector(
                    label = "Source profile",
                    selectedText = source?.name ?: "Select…",
                    options = profiles.map { it.id to it.name },
                    onSelect = {
                        sourceId = it
                        resetCountsFor(profiles.firstOrNull { p -> p.id == it })
                    },
                )
                Spacer(Modifier.height(10.dp))
                if (source == null || target == null) {
                    EmptyState("Choose a target and a source profile.")
                } else if (source.id == target.id) {
                    Text(
                        "Target and source must be different profiles.",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else if (source.clones.isEmpty()) {
                    EmptyState("${source.name} has no clones to merge.")
                } else {
                    Text(
                        "Clone counts from ${source.name}",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(4.dp))
                    source.clones.forEach { clone ->
                        val count = counts[clone.id] ?: 1
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = clone.displayName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = clone.domain,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            TextButton(onClick = {
                                counts[clone.id] = ((counts[clone.id] ?: 1) - 1).coerceIn(0, 12)
                            }) { Text("−") }
                            Text(
                                text = count.toString(),
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.width(24.dp),
                            )
                            TextButton(onClick = {
                                counts[clone.id] = ((counts[clone.id] ?: 1) + 1).coerceIn(0, 12)
                            }) { Text("+") }
                        }
                    }
                    val total = counts.values.sum()
                    Text(
                        text = "$total clone copy(ies) will be added to ${target.name}.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (target != null && source != null && source.id != target.id) {
                        onMerge(target, source, counts.toMap())
                    }
                },
                enabled = target != null && source != null && source.id != target.id && counts.values.sum() > 0,
            ) { Text("Merge") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun CloneEditorDialog(
    draft: CloneConfig,
    isNew: Boolean,
    store: ProfileStore,
    onSaved: (CloneConfig) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(draft.name) }
    var domain by remember { mutableStateOf(draft.domain) }
    var publicKey by remember { mutableStateOf(draft.publicKey) }
    var sshAddr by remember { mutableStateOf(draft.ssh.addr) }
    var sshUser by remember { mutableStateOf(draft.ssh.user) }
    var password by remember { mutableStateOf(draft.ssh.password) }
    var privateKey by remember { mutableStateOf(draft.ssh.privateKey) }
    var hostKeySha256 by remember { mutableStateOf(draft.ssh.hostKeySha256) }
    var hostKeyAuthorizedKey by remember { mutableStateOf(draft.ssh.hostKeyAuthorizedKey) }
    var allowInsecure by remember { mutableStateOf(draft.ssh.allowInsecureHostKey) }
    var sshTimeoutMs by remember { mutableStateOf(draft.ssh.timeoutMs) }
    var udpgwHost by remember { mutableStateOf(draft.udpgw.host) }
    var udpgwPort by remember { mutableStateOf(draft.udpgw.port) }
    var disableDomainResolve by remember { mutableStateOf(draft.udpgw.disableDomainResolve) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    Dialog(
        onDismissRequest = { if (!saving) onDismiss() },
        // Without this the dialog gets no inset values on recent Android, and
        // its bottom controls end up under the navigation bar.
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                Modifier
                    .fillMaxSize()
                    .systemBarsPadding()
                    .imePadding()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = if (isNew) "Add clone" else "Edit clone",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        MonoText("id: ${draft.id}", size = 11)
                    }
                    TextButton(onClick = onDismiss, enabled = !saving) { Text("Cancel") }
                    Spacer(Modifier.width(6.dp))
                    Button(
                        enabled = !saving,
                        onClick = {
                            error = null
                            val edited = draft.copy(
                                name = name.trim(),
                                domain = domain.trim(),
                                publicKey = publicKey.trim(),
                                ssh = SshConfig(
                                    addr = sshAddr.trim(),
                                    user = sshUser.trim(),
                                    password = password,
                                    privateKey = privateKey.trim(),
                                    hostKeySha256 = hostKeySha256.trim(),
                                    hostKeyAuthorizedKey = hostKeyAuthorizedKey.trim(),
                                    allowInsecureHostKey = allowInsecure,
                                    timeoutMs = sshTimeoutMs,
                                ),
                                udpgw = UdpgwConfig(
                                    host = udpgwHost.trim(),
                                    port = udpgwPort,
                                    disableDomainResolve = disableDomainResolve,
                                ),
                            )
                            saving = true
                            scope.launch {
                                val result = withContext(Dispatchers.IO) { CoreActions.saveClone(store, edited) }
                                saving = false
                                result.onSuccess { onSaved(it) }
                                    .onFailure { error = it.messageOr() }
                            }
                        },
                    ) {
                        if (saving) {
                            CircularProgressIndicator(
                                modifier = Modifier
                                    .width(18.dp)
                                    .height(18.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Text("Save")
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Credentials are stored in app-private preferences (excluded from backup) and are never written to logs.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text("Identity & dnstt tunnel", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("Display name") },
                        placeholder = { Text("Frankfurt mobile") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = domain,
                        onValueChange = { domain = it },
                        label = { Text("Tunnel domain") },
                        placeholder = { Text("t.example.com") },
                        supportingText = { Text("Nameserver delegation zone served by dnstt-server. Shorter domains leave more bytes per DNS query.") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = publicKey,
                        onValueChange = { publicKey = it },
                        label = { Text("Server public key (64 hex)") },
                        singleLine = true,
                        textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Spacer(Modifier.height(2.dp))
                    Text("SSH over tunnel", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(
                        value = sshAddr,
                        onValueChange = { sshAddr = it },
                        label = { Text("SSH address (host:port)") },
                        placeholder = { Text("127.0.0.1:22") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = sshUser,
                        onValueChange = { sshUser = it },
                        label = { Text("SSH user") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("SSH password (optional if key set)") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = privateKey,
                        onValueChange = { privateKey = it },
                        label = { Text("SSH private key (PEM / OpenSSH, optional)") },
                        supportingText = { Text("Unencrypted private key. Leave empty to use password authentication.") },
                        minLines = 3,
                        maxLines = 7,
                        textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = hostKeySha256,
                        onValueChange = { hostKeySha256 = it },
                        label = { Text("Host key SHA-256 fingerprint") },
                        supportingText = { Text("Recommended pin: SHA256:… base64 or 64 hex characters from ssh-keygen -lf.") },
                        singleLine = true,
                        textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = hostKeyAuthorizedKey,
                        onValueChange = { hostKeyAuthorizedKey = it },
                        label = { Text("or host key authorized_keys line") },
                        supportingText = { Text("Alternative pin: ssh-ed25519 AAAA… comment") },
                        minLines = 2,
                        maxLines = 4,
                        textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Allow insecure host key", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "Only when neither pin is set. Vulnerable to MITM by the SSH endpoint; avoid in production.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        Switch(checked = allowInsecure, onCheckedChange = { allowInsecure = it })
                    }
                    IntField(
                        label = "SSH / channel timeout (ms)",
                        value = sshTimeoutMs,
                        onChange = { sshTimeoutMs = it },
                        modifier = Modifier.fillMaxWidth(),
                        supporting = "1000–120000 ms. Bounds connect and direct-tcpip channel opens.",
                    )

                    Spacer(Modifier.height(2.dp))
                    Text("UDP gateway (badvpn udpgw)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(
                        value = udpgwHost,
                        onValueChange = { udpgwHost = it },
                        label = { Text("udpgw host (from SSH server's perspective)") },
                        placeholder = { Text("127.0.0.1") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    IntField(
                        label = "udpgw port",
                        value = udpgwPort,
                        onChange = { udpgwPort = it },
                        modifier = Modifier.fillMaxWidth(),
                        supporting = "Default 7300. Reached via SSH direct-tcpip.",
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Disable HEV domain resolution", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "By default mapdns-synthesized 100.64.0.0/10 destinations are resolved through the shared resolver pool before udpgw, which only accepts IP literals.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = disableDomainResolve, onCheckedChange = { disableDomainResolve = it })
                    }

                    error?.let {
                        Text(
                            text = it,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    Spacer(Modifier.height(48.dp))
                }
            }
        }
    }
}
