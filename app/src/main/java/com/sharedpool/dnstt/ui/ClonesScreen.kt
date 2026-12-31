package com.sharedpool.dnstt.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sharedpool.dnstt.core.CloneConfig
import com.sharedpool.dnstt.core.CloneStatus
import com.sharedpool.dnstt.core.CoreActions
import com.sharedpool.dnstt.core.UpstreamStat
import com.sharedpool.dnstt.core.formatBytes
import com.sharedpool.dnstt.core.formatRtt
import com.sharedpool.dnstt.core.messageOr
import com.sharedpool.dnstt.core.strategyLabel
import com.sharedpool.dnstt.data.ProfileStore
import com.sharedpool.dnstt.ui.theme.LocalSpColors
import com.sharedpool.dnstt.vpn.RuntimeState
import com.sharedpool.dnstt.vpn.VpnPhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ClonesScreen(
    store: ProfileStore,
    onMessage: (String) -> Unit,
    onOpenProfiles: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val sc = LocalSpColors.current
    val profiles by store.profiles.collectAsStateWithLifecycle()
    val activeId by store.activeProfileId.collectAsStateWithLifecycle()
    val runtime by RuntimeState.runtime.collectAsStateWithLifecycle()
    val telemetry by RuntimeState.telemetry.collectAsStateWithLifecycle()
    val activeProfile = profiles.firstOrNull { it.id == activeId } ?: profiles.firstOrNull()
    val scope = rememberCoroutineScope()

    val connected = runtime.phase == VpnPhase.RUNNING
    val live = connected && telemetry?.running == true
    val statuses: Map<String, CloneStatus> = if (live) telemetry?.clones.orEmpty().associateBy { it.id } else emptyMap()
    val upstreams: Map<String, UpstreamStat> = if (live) telemetry?.balancer?.upstreams.orEmpty().associateBy { it.id } else emptyMap()
    val configured = activeProfile?.clones.orEmpty()
    val connectedCount = if (live) statuses.values.count { isCloneConnected(it.state) } else 0

    var filter by remember { mutableStateOf("all") }
    var query by remember { mutableStateOf("") }
    var menuClone by remember { mutableStateOf<CloneConfig?>(null) }
    var deleting by remember { mutableStateOf<CloneConfig?>(null) }

    val filtered = configured.filter { clone ->
        val status = statuses[clone.id]
        val state = status?.state ?: if (live) "connecting" else "offline"
        val matchesFilter = when (filter) {
            "connected" -> live && isCloneConnected(state)
            "reconnecting" -> live && state == "reconnecting"
            "error" -> live && state == "error"
            "offline" -> !live || state == "stopped"
            else -> true
        }
        val q = query.trim().lowercase()
        val matchesQuery = q.isEmpty() ||
            clone.displayName.lowercase().contains(q) ||
            clone.domain.lowercase().contains(q) ||
            clone.ssh.addr.lowercase().contains(q) ||
            clone.id.lowercase().contains(q)
        matchesFilter && matchesQuery
    }

    LazyColumn(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            PageHeader(title = "Clones", subtitle = "Worker fleet & adaptive flow balancer") {
                SpChip(
                    text = "$connectedCount/${configured.size} connected",
                    color = if (connectedCount > 0) sc.green else sc.muted,
                    showDot = connectedCount > 0,
                )
            }
        }

        // Load balancer summary
        item {
            SpCard {
                CardHeader(title = "Clone Load Balancer") {
                    SpButton("Tune", onClick = onOpenSettings, small = true)
                }
                val profile = activeProfile
                val bal = telemetry?.balancer
                val activeUpstreams = bal?.upstreams?.count { it.cooldownRemainingMs <= 0L && it.failStreak == 0 } ?: 0
                Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    StatTile(
                        label = "Strategy",
                        value = strategyLabel(profile?.pool?.strategy ?: "auto"),
                        modifier = Modifier.weight(1f),
                        valueColor = sc.accentHi,
                    )
                    StatTile(
                        label = "Upstreams",
                        value = if (live) "$activeUpstreams/${bal?.upstreams?.size ?: 0}" else "${configured.size}",
                        modifier = Modifier.weight(1f),
                    )
                    StatTile(
                        label = "Relays",
                        value = if (live) "${telemetry?.aggregate?.activeRelays ?: 0L}" else "—",
                        modifier = Modifier.weight(1f),
                    )
                }
                val best = if (live) bal?.upstreams?.minByOrNull { it.score } else null
                SpNote(
                    text = if (best != null) {
                        "Best upstream: ${best.id} · handshake ${formatRtt(best.ewmaHandshakeMs)} · hedge ${profile?.balancer?.hedgeDelayMs ?: 250} ms · attempts ${profile?.balancer?.maxAttempts ?: 3}"
                    } else {
                        "Hedge ${profile?.balancer?.hedgeDelayMs ?: 250} ms · attempts ${profile?.balancer?.maxAttempts ?: 3} · connect to see live decisions"
                    },
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }

        // Actions + search
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SpButton(
                    text = "Add clone",
                    onClick = onOpenProfiles,
                    variant = SpButtonVariant.Primary,
                    small = true,
                    leadingIcon = Icons.Filled.Add,
                )
                SpTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = "Search clones…",
                    modifier = Modifier.weight(1f),
                )
            }
        }
        item {
            FilterChipsRow(
                options = listOf(
                    "all" to "All",
                    "connected" to "Connected",
                    "reconnecting" to "Reconnecting",
                    "error" to "Error",
                    "offline" to "Offline",
                ),
                selected = filter,
                onSelect = { filter = it },
            )
        }

        if (filtered.isEmpty()) {
            item {
                SpNote(
                    if (configured.isEmpty()) "No clones configured yet. Open Profiles to add a dnstt + SSH clone."
                    else "No clones match this filter."
                )
            }
        }

        items(filtered, key = { it.id }) { clone ->
            val status = statuses[clone.id]
            val up = upstreams[clone.id]
            val state = status?.state ?: if (live) "connecting" else "offline"
            val dim = status != null && !isCloneConnected(state)
            CloneItemCard(
                clone = clone,
                status = status,
                upstream = up,
                state = state,
                dim = dim,
                onMenu = { menuClone = clone },
            )
        }

        item {
            SpNote(
                "Live edits: while connected, a changed clone is started and swapped in before its old instance is stopped. Sibling clones and the shared pool stay untouched."
            )
        }
        item { Spacer(Modifier.height(6.dp)) }
    }

    val menu = menuClone
    if (menu != null) {
        ModalBottomSheet(
            onDismissRequest = { menuClone = null },
            containerColor = sc.surface,
            contentColor = sc.text,
        ) {
            val status = statuses[menu.id]
            val state = status?.state ?: if (live) "connecting" else "offline"
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 24.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = menu.displayName,
                        color = sc.text,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    SpChip(stateLabel(state), stateColor(state))
                }
                SheetRow("Open in Profiles") {
                    menuClone = null
                    onOpenProfiles()
                }
                SheetRow("Edit clone") {
                    menuClone = null
                    onOpenProfiles()
                }
                SheetRow("Delete clone", danger = true) {
                    menuClone = null
                    deleting = menu
                }
            }
        }
    }

    val pendingDelete = deleting
    if (pendingDelete != null) {
        ConfirmDialog(
            title = "Remove clone?",
            text = "Remove ${pendingDelete.displayName} (${pendingDelete.domain})? If connected, only this clone stops; sibling clones keep running.",
            confirmLabel = "Remove",
            destructive = true,
            onConfirm = {
                deleting = null
                scope.launch {
                    val result = withContext(Dispatchers.IO) { CoreActions.removeClone(store, pendingDelete.id) }
                    result.onSuccess { onMessage("Clone ${pendingDelete.displayName} removed") }
                        .onFailure { onMessage("Could not remove clone: ${it.messageOr()}") }
                }
            },
            onDismiss = { deleting = null },
        )
    }
}

@Composable
private fun CloneItemCard(
    clone: CloneConfig,
    status: CloneStatus?,
    upstream: UpstreamStat?,
    state: String,
    dim: Boolean,
    onMenu: () -> Unit,
) {
    val sc = LocalSpColors.current
    val color = stateColor(state)
    SpCard(modifier = Modifier.alpha(if (dim) 0.66f else 1f), padding = 12) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusDot(color, 7)
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = clone.displayName,
                    color = sc.text,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${clone.domain} → ${clone.ssh.addr}",
                    color = sc.muted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            SpChip(stateLabel(state), color)
            Spacer(Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(sc.surface2)
                    .clickable(onClick = onMenu),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.MoreVert, contentDescription = "Clone actions", tint = sc.text, modifier = Modifier.size(18.dp))
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Load", color = sc.muted, fontSize = 11.5.sp)
            val streams = status?.activeStreams ?: 0L
            SpBar(
                fraction = if (upstream != null) (upstream.activeRelays / 10f) else (streams / 10f).toFloat(),
                color = sc.accentHi,
                modifier = Modifier.weight(1f),
            )
            Text("$streams streams", color = sc.text, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(8.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(sc.border)
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MiniLabeledValue(
                label = "RTT",
                value = if (upstream != null) formatRtt(upstream.ewmaHandshakeMs) else "—",
                modifier = Modifier.weight(1f),
            )
            MiniLabeledValue(
                label = "Traffic",
                value = if (status != null) "↓${formatBytes(status.rxBytes)} ↑${formatBytes(status.txBytes)}" else "—",
                modifier = Modifier.weight(1.4f),
            )
            MiniLabeledValue(
                label = "Reconnects",
                value = status?.reconnects?.toString() ?: "—",
                modifier = Modifier.weight(1f),
            )
        }
        if (status?.lastError?.isNotBlank() == true) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = status.lastError,
                color = sc.red,
                fontSize = 11.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SheetRow(label: String, danger: Boolean = false, onClick: () -> Unit) {
    val sc = LocalSpColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = if (danger) sc.red else sc.text,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}
