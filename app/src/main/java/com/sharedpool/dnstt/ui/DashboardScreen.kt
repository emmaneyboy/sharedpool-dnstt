package com.sharedpool.dnstt.ui

import android.os.SystemClock
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sharedpool.dnstt.core.CloneStatus
import com.sharedpool.dnstt.core.Telemetry
import com.sharedpool.dnstt.core.formatBitsPerSecond
import com.sharedpool.dnstt.core.formatBytes
import com.sharedpool.dnstt.core.formatDuration
import com.sharedpool.dnstt.core.formatTime
import com.sharedpool.dnstt.data.ProfileStore
import com.sharedpool.dnstt.data.TunSettings
import com.sharedpool.dnstt.vpn.HevConfig
import com.sharedpool.dnstt.vpn.RuntimeState
import com.sharedpool.dnstt.vpn.VpnPhase

private data class TrafficSample(val tx: Long, val rx: Long, val elapsedMs: Long)

@Composable
fun DashboardScreen(
    store: ProfileStore,
    onConnectRequested: () -> Unit,
    onDisconnect: () -> Unit,
    onSwitchProfile: (String) -> Unit,
    onMessage: (String) -> Unit,
) {
    val profiles by store.profiles.collectAsStateWithLifecycle()
    val activeId by store.activeProfileId.collectAsStateWithLifecycle()
    val runtime by RuntimeState.runtime.collectAsStateWithLifecycle()
    val telemetry by RuntimeState.telemetry.collectAsStateWithLifecycle()
    val activeProfile = profiles.firstOrNull { it.id == activeId } ?: profiles.firstOrNull()

    var txRate by remember { mutableStateOf(0.0) }
    var rxRate by remember { mutableStateOf(0.0) }
    var previous by remember { mutableStateOf<TrafficSample?>(null) }

    LaunchedEffect(telemetry) {
        val t = telemetry
        if (t == null || !t.running) {
            previous = null
            txRate = 0.0
            rxRate = 0.0
            return@LaunchedEffect
        }
        val now = SystemClock.elapsedRealtime()
        val prev = previous
        if (prev != null && now > prev.elapsedMs) {
            val dt = (now - prev.elapsedMs) / 1000.0
            txRate = (t.aggregate.txBytes - prev.tx).coerceAtLeast(0L) / dt
            rxRate = (t.aggregate.rxBytes - prev.rx).coerceAtLeast(0L) / dt
        }
        previous = TrafficSample(t.aggregate.txBytes, t.aggregate.rxBytes, now)
    }

    val statusColor = when (runtime.phase) {
        VpnPhase.RUNNING -> stateColor("connected")
        VpnPhase.STARTING, VpnPhase.STOPPING -> stateColor("connecting")
        VpnPhase.ERROR -> stateColor("error")
        VpnPhase.STOPPED -> stateColor("stopped")
    }
    val statusLabel = when (runtime.phase) {
        VpnPhase.RUNNING -> "Connected"
        VpnPhase.STARTING -> "Connecting"
        VpnPhase.STOPPING -> "Stopping"
        VpnPhase.ERROR -> "Error"
        VpnPhase.STOPPED -> "Disconnected"
    }
    val displayProfileName = when {
        runtime.phase == VpnPhase.RUNNING && runtime.profileName.isNotBlank() -> runtime.profileName
        activeProfile != null -> activeProfile.name
        else -> "No profile"
    }

    LazyColumn(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ------------------------------------------------------------------
        // Connection + quick profile switcher
        // ------------------------------------------------------------------
        item {
            SectionCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(statusColor, 12)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = displayProfileName,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = when (runtime.phase) {
                                VpnPhase.RUNNING -> "Tunnel active · ${runtime.mtu} MTU"
                                VpnPhase.STARTING -> runtime.message.ifBlank { "Starting tunnel…" }
                                VpnPhase.STOPPING -> "Stopping tunnel…"
                                VpnPhase.ERROR -> "Connection failed"
                                VpnPhase.STOPPED -> "Ready to connect"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Pill(statusLabel, statusColor)
                }

                if (runtime.phase == VpnPhase.ERROR && runtime.error.isNotBlank()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = runtime.error,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (runtime.phase == VpnPhase.STARTING || runtime.phase == VpnPhase.STOPPING) {
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                Spacer(Modifier.height(14.dp))

                when (runtime.phase) {
                    VpnPhase.RUNNING -> {
                        OutlinedButton(
                            onClick = onDisconnect,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(52.dp),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error,
                            ),
                        ) {
                            Text("Disconnect", fontWeight = FontWeight.SemiBold)
                        }
                    }
                    VpnPhase.STARTING, VpnPhase.STOPPING -> {
                        OutlinedButton(
                            onClick = onDisconnect,
                            enabled = runtime.phase != VpnPhase.STOPPING,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(52.dp),
                        ) {
                            Text(if (runtime.phase == VpnPhase.STOPPING) "Stopping…" else "Cancel")
                        }
                    }
                    VpnPhase.STOPPED, VpnPhase.ERROR -> {
                        Button(
                            onClick = {
                                val profile = activeProfile
                                if (profile == null) {
                                    onMessage("Create a profile first.")
                                } else {
                                    val error = HevConfig.validate(profile)
                                    if (error != null) onMessage(error) else onConnectRequested()
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(52.dp),
                        ) {
                            Text("Connect", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))
                Text(
                    text = "Quick profile switcher",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    profiles.forEach { profile ->
                        val selected = profile.id == activeId
                        FilterChip(
                            selected = selected,
                            onClick = {
                                if (!selected) {
                                    onSwitchProfile(profile.id)
                                    if (runtime.active) {
                                        onMessage("Reconnecting with ${profile.name}…")
                                    } else {
                                        onMessage("Active profile: ${profile.name}")
                                    }
                                }
                            },
                            label = {
                                Text(
                                    text = profile.name,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                        )
                    }
                }
                if (runtime.active) {
                    Text(
                        text = "Switching profiles while connected restarts the tunnel; other controls stay live.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // ------------------------------------------------------------------
        // Throughput / uptime / relay counters
        // ------------------------------------------------------------------
        item {
            val running = runtime.phase == VpnPhase.RUNNING && telemetry?.running == true
            val agg = telemetry?.aggregate
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatCard(
                    modifier = Modifier.weight(1f),
                    label = "Download",
                    value = if (running) formatBitsPerSecond(rxRate) else "—",
                    detail = if (running && agg != null) "${formatBytes(agg.rxBytes)} total" else "RX through tunnel",
                )
                StatCard(
                    modifier = Modifier.weight(1f),
                    label = "Upload",
                    value = if (running) formatBitsPerSecond(txRate) else "—",
                    detail = if (running && agg != null) "${formatBytes(agg.txBytes)} total" else "TX through tunnel",
                )
            }
        }
        item {
            val running = runtime.phase == VpnPhase.RUNNING && telemetry?.running == true
            val agg = telemetry?.aggregate
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatCard(
                    modifier = Modifier.weight(1f),
                    label = "Uptime",
                    value = if (running) formatDuration(telemetry?.uptimeMs ?: 0L) else "—",
                    detail = if (running) "Since ${formatTime(runtime.startedAtMs)}" else "Not connected",
                )
                StatCard(
                    modifier = Modifier.weight(1f),
                    label = "Active relays",
                    value = if (running) (agg?.activeRelays ?: 0L).toString() else "—",
                    detail = if (running) {
                        val up = telemetry?.clones?.count { it.state == "connected" } ?: 0
                        "$up/${telemetry?.clones?.size ?: 0} clones connected"
                    } else {
                        "Balancer streams"
                    },
                )
            }
        }

        // ------------------------------------------------------------------
        // TUN / HEV / VpnService status
        // ------------------------------------------------------------------
        item {
            val tun = activeProfile?.tun
            SectionCard(title = "VpnService, TUN & HEV") {
                KeyValueRow("VPN state", statusLabel)
                KeyValueRow("TUN established", if (runtime.tunEstablished) "Yes (${runtime.mtu} MTU)" else "No")
                KeyValueRow("hev-socks5-tunnel", if (runtime.hevRunning) "Running" else "Stopped")
                KeyValueRow(
                    "TUN addresses",
                    if (runtime.tunEstablished) {
                        runtime.ipv4Address + (if (runtime.ipv6Address.isNotBlank()) " / ${runtime.ipv6Address}" else " / IPv6 not routed")
                    } else {
                        tun?.let { "${it.ipv4Address} / ${if (it.ipv6LeakProtection) it.ipv6Address else "IPv6 not routed"}" } ?: "—"
                    },
                )
                KeyValueRow("Virtual DNS (mapdns)", runtime.dnsAddress.ifBlank { tun?.dnsAddress ?: "—" })
                KeyValueRow("Balancer listen", runtime.listenAddr.ifBlank { telemetry?.listenAddr.orEmpty().ifBlank { "—" } })
                KeyValueRow("SOCKS5 port", runtime.socksPort.takeIf { it > 0 }?.toString() ?: "—")
                KeyValueRow(
                    "Split tunnel",
                    TunSettings.splitModeLabel(runtime.splitMode.ifBlank { tun?.splitTunnelMode ?: TunSettings.SPLIT_OFF }) +
                        if ((tun?.splitPackages?.isNotEmpty() == true)) " (${tun.splitPackages.size} apps)" else "",
                )
                if (runtime.phase == VpnPhase.RUNNING && runtime.ipv6Address.isBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "IPv6 leak protection is off for this profile: IPv6 traffic is not routed into the tunnel.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }

        // ------------------------------------------------------------------
        // Active clones
        // ------------------------------------------------------------------
        val liveTelemetry: Telemetry? = telemetry
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Active clones",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                if (liveTelemetry != null && liveTelemetry.running) {
                    val connected = liveTelemetry.clones.count { it.state == "connected" }
                    Pill("$connected/${liveTelemetry.clones.size} connected", stateColor(if (connected > 0) "connected" else "degraded"))
                }
            }
        }
        val cloneStatuses = liveTelemetry?.clones.orEmpty()
        if (cloneStatuses.isEmpty()) {
            item {
                SectionCard {
                    val configured = activeProfile?.clones?.size ?: 0
                    EmptyState(
                        when {
                            runtime.phase == VpnPhase.RUNNING -> "No clones are registered with the running core. Add one in Profiles & Clones."
                            configured > 0 -> "$configured clone(s) configured. Connect to see live states, resolvers and per-clone counters."
                            else -> "No clones configured yet. Open Profiles & Clones to add a dnstt + SSH clone."
                        }
                    )
                }
            }
        } else {
            items(cloneStatuses, key = { it.id }) { status ->
                CloneStatusCard(status)
            }
        }
        item { Spacer(Modifier.height(8.dp)) }
    }
}

@Composable
private fun StatCard(modifier: Modifier, label: String, value: String, detail: String) {
    Card(modifier = modifier) {
        Column(Modifier.padding(14.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = detail,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun KeyValueRow(key: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = key,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(140.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun CloneStatusCard(status: CloneStatus) {
    val color = stateColor(status.state)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusDot(color)
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = status.name.ifBlank { status.id },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${status.domain} → ${status.sshAddr}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Pill(stateLabel(status.state), color)
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                LabeledValue("Tunnel MTU", if (status.tunnelMtu > 0) status.tunnelMtu.toString() else "—")
                LabeledValue("Last resolver", status.lastResolver.ifBlank { "—" })
                LabeledValue("Reconnects", status.reconnects.toString())
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = "↑ ${formatBytes(status.txBytes)}   ↓ ${formatBytes(status.rxBytes)}   ·   ${status.activeStreams} active streams",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (status.lastError.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = status.lastError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}
