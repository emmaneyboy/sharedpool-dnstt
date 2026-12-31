package com.sharedpool.dnstt.ui

import android.os.SystemClock
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sharedpool.dnstt.core.EngineBridge
import com.sharedpool.dnstt.core.LogEntry
import com.sharedpool.dnstt.core.ResolverState
import com.sharedpool.dnstt.core.Telemetry
import com.sharedpool.dnstt.core.formatBps
import com.sharedpool.dnstt.core.formatBytes
import com.sharedpool.dnstt.core.formatRtt
import com.sharedpool.dnstt.core.formatTime
import com.sharedpool.dnstt.core.strategyLabel
import com.sharedpool.dnstt.data.ProfileStore
import com.sharedpool.dnstt.data.TunSettings
import com.sharedpool.dnstt.ui.theme.LocalSpColors
import com.sharedpool.dnstt.vpn.RuntimeState
import com.sharedpool.dnstt.vpn.VpnController
import com.sharedpool.dnstt.vpn.VpnPhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

private data class TrafficSample(val tx: Long, val rx: Long, val elapsedMs: Long)

private fun hms(ms: Long): String {
    val total = (ms.coerceAtLeast(0L) / 1000L)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
}

@Composable
fun CockpitScreen(
    store: ProfileStore,
    onConnectRequested: () -> Unit,
    onDisconnect: () -> Unit,
    onSwitchProfile: (String) -> Unit,
    onMessage: (String) -> Unit,
    onNavigate: (String) -> Unit,
) {
    val sc = LocalSpColors.current
    val context = LocalContext.current
    val profiles by store.profiles.collectAsStateWithLifecycle()
    val activeId by store.activeProfileId.collectAsStateWithLifecycle()
    val runtime by RuntimeState.runtime.collectAsStateWithLifecycle()
    val telemetry by RuntimeState.telemetry.collectAsStateWithLifecycle()
    val activeProfile = profiles.firstOrNull { it.id == activeId } ?: profiles.firstOrNull()

    val connected = runtime.phase == VpnPhase.RUNNING
    val telemetryLive = connected && telemetry?.running == true

    var txRate by remember { mutableStateOf(0.0) }
    var rxRate by remember { mutableStateOf(0.0) }
    var previous by remember { mutableStateOf<TrafficSample?>(null) }
    var baselineRx by remember { mutableStateOf(0L) }
    var baselineTx by remember { mutableStateOf(0L) }
    var baseUptimeMs by remember { mutableStateOf(0L) }
    val downHistory = remember { mutableStateListOf<Float>() }
    val upHistory = remember { mutableStateListOf<Float>() }
    var recentLogs by remember { mutableStateOf<List<LogEntry>>(emptyList()) }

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
        if (t.uptimeMs < baseUptimeMs) baseUptimeMs = 0L
        downHistory.add(rxRate.toFloat())
        upHistory.add(txRate.toFloat())
        while (downHistory.size > 24) downHistory.removeAt(0)
        while (upHistory.size > 24) upHistory.removeAt(0)
    }

    LaunchedEffect(telemetryLive, telemetry?.logs?.newestSeq) {
        if (!telemetryLive) return@LaunchedEffect
        val newest = telemetry?.logs?.newestSeq ?: 0L
        val afterSeq = (newest - 4L).coerceAtLeast(0L)
        val result = withContext(Dispatchers.IO) { EngineBridge.logs("all", "", afterSeq, 10) }
        result.onSuccess { page ->
            if (page.entries.isNotEmpty()) recentLogs = page.entries
        }
    }

    val statusColor = when (runtime.phase) {
        VpnPhase.RUNNING -> sc.green
        VpnPhase.STARTING, VpnPhase.STOPPING -> sc.blue
        VpnPhase.ERROR -> sc.red
        VpnPhase.STOPPED -> sc.muted
    }
    val statusLabel = when (runtime.phase) {
        VpnPhase.RUNNING -> "Connected"
        VpnPhase.STARTING -> "Connecting"
        VpnPhase.STOPPING -> "Stopping"
        VpnPhase.ERROR -> "Error"
        VpnPhase.STOPPED -> "Disconnected"
    }
    val chipLabel = when (runtime.phase) {
        VpnPhase.RUNNING -> "Healthy"
        VpnPhase.STARTING, VpnPhase.STOPPING -> "Connecting"
        VpnPhase.ERROR -> "Error"
        VpnPhase.STOPPED -> "Offline"
    }
    val agg = telemetry?.aggregate
    val clones = telemetry?.clones.orEmpty()
    val connectedClones = if (connected) clones.count { isCloneConnected(it.state) } else 0
    val totalClones = activeProfile?.clones?.size ?: clones.size
    val flows = if (telemetryLive) agg?.activeRelays ?: 0L else 0L
    val uptimeMs = if (telemetryLive) ((telemetry?.uptimeMs ?: 0L) - baseUptimeMs).coerceAtLeast(0L) else 0L
    val sessionBytes = if (telemetryLive && agg != null) {
        (agg.rxBytes - baselineRx).coerceAtLeast(0L) + (agg.txBytes - baselineTx).coerceAtLeast(0L)
    } else 0L
    val downNow = if (telemetryLive) rxRate else 0.0
    val upNow = if (telemetryLive) txRate else 0.0

    val poolResolvers: List<ResolverState> = if (telemetryLive) {
        telemetry?.pool?.resolvers.orEmpty()
    } else {
        activeProfile?.resolvers.orEmpty().map { r ->
            ResolverState(id = r.id, addr = r.addr, domainSuffix = r.domainSuffix, state = "idle", weight = r.weight)
        }
    }
    val maxCapacity = poolResolvers.maxOfOrNull { it.capacityQps } ?: 0.0

    LazyColumn(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ------------------------------------------------------------------
        // Hero card: state, rates, throughput chart, actions
        // ------------------------------------------------------------------
        item {
            SpCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(if (connected) sc.greenSoft else sc.surface3),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (runtime.phase == VpnPhase.ERROR) Icons.Filled.Warning else Icons.Filled.Lock,
                            contentDescription = null,
                            tint = if (connected) sc.green else if (runtime.phase == VpnPhase.ERROR) sc.red else sc.faint,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = if (connected) "Connected" else statusLabel,
                            color = sc.text,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                        )
                        Text(
                            text = if (connected) {
                                "up ${hms(uptimeMs)} · $connectedClones/$totalClones clones connected · $flows active flows"
                            } else {
                                "VpnService stopped · 0 active flows"
                            },
                            color = sc.muted,
                            fontSize = 11.5.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    SpChip(text = chipLabel, color = statusColor, showDot = true)
                }

                if (runtime.phase == VpnPhase.ERROR && runtime.error.isNotBlank()) {
                    Spacer(Modifier.height(10.dp))
                    SpNote(runtime.error, warn = true)
                }

                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(sc.surface2)
                        .padding(horizontal = 10.dp, vertical = 9.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "↓ ${formatBps(downNow)}",
                            color = sc.green,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                        )
                        Text("DOWNLOAD", color = sc.muted, fontSize = 10.sp, letterSpacing = 0.4.sp)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "↑ ${formatBps(upNow)}",
                            color = sc.blue,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                        )
                        Text("UPLOAD", color = sc.muted, fontSize = 10.sp, letterSpacing = 0.4.sp)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = formatBytes(sessionBytes),
                            color = sc.text,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                        )
                        Text("SESSION", color = sc.muted, fontSize = 10.sp, letterSpacing = 0.4.sp)
                    }
                }

                Spacer(Modifier.height(12.dp))
                val maxNow = (downHistory.maxOrNull() ?: 0f) * 1.15f
                SparklineChart(
                    down = downHistory.toList(),
                    up = upHistory.toList(),
                    maxLabel = if (maxNow > 0f) formatBps(maxNow.toDouble()) else "—",
                    paused = !connected,
                )

                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SpButton(
                        text = when (runtime.phase) {
                            VpnPhase.RUNNING -> "Disconnect"
                            VpnPhase.STARTING -> "Cancel"
                            VpnPhase.STOPPING -> "Stopping"
                            else -> "Connect"
                        },
                        onClick = {
                            if (runtime.phase == VpnPhase.RUNNING || runtime.phase == VpnPhase.STARTING) {
                                onDisconnect()
                            } else {
                                onConnectRequested()
                            }
                        },
                        enabled = runtime.phase != VpnPhase.STOPPING,
                        variant = if (connected) SpButtonVariant.Danger else SpButtonVariant.Primary,
                        modifier = Modifier.weight(1.4f),
                    )
                    SpButton(
                        text = "Reconnect",
                        onClick = {
                            if (runtime.active) {
                                VpnController.restart(context)
                            } else {
                                onConnectRequested()
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    SpButton(
                        text = "Reset",
                        onClick = {
                            baselineRx = telemetry?.aggregate?.rxBytes ?: 0L
                            baselineTx = telemetry?.aggregate?.txBytes ?: 0L
                            baseUptimeMs = telemetry?.uptimeMs ?: 0L
                            downHistory.clear()
                            upHistory.clear()
                            onMessage("Session stats reset")
                        },
                        variant = SpButtonVariant.Ghost,
                    )
                }
                if (runtime.active && activeProfile != null) {
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("Profile", color = sc.muted, fontSize = 12.sp)
                        Text(
                            text = runtime.profileName.ifBlank { activeProfile.name },
                            color = sc.text,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        LinkButton("Switch →", onClick = { onNavigate(Routes.PROFILES) })
                    }
                }
            }
        }

        // ------------------------------------------------------------------
        // Session details
        // ------------------------------------------------------------------
        item {
            SpCard {
                CardHeader(title = "Session") {
                    SpChip("VpnService", sc.accentHi)
                }
                val profile = activeProfile
                KvRow("Profile", profile?.name ?: "—")
                KvRow(
                    "SOCKS5",
                    if (runtime.socksPort > 0) "127.0.0.1:${runtime.socksPort}" else "—",
                    mono = true,
                    trailing = if (runtime.socksPort > 0) {
                        { CopyButton("127.0.0.1:${runtime.socksPort}", { onMessage("Copied: $it") }) }
                    } else null,
                )
                KvRow(
                    "DNS",
                    runtime.dnsAddress.ifBlank { profile?.tun?.dnsServers()?.joinToString(", ") ?: "—" },
                    mono = true,
                )
                KvRow(
                    "Split tunnel",
                    TunSettings.splitModeLabel(runtime.splitMode.ifBlank { profile?.tun?.splitTunnelMode ?: TunSettings.SPLIT_OFF }),
                )
                KvRow(
                    "IPv6 leak protection",
                    if (runtime.ipv6Address.isNotBlank() || (profile?.tun?.ipv6LeakProtection == true)) "Protected" else "Not routed",
                    valueColor = if (runtime.ipv6Address.isNotBlank() || (profile?.tun?.ipv6LeakProtection == true)) sc.green else sc.amber,
                )
                KvRow(
                    "TUN / HEV",
                    when {
                        connected -> "MTU ${runtime.mtu} · HEV running"
                        runtime.phase == VpnPhase.ERROR -> "Failed"
                        else -> "Stopped"
                    },
                    valueColor = if (connected) sc.text else sc.muted,
                )
                KvRow(
                    "Active flows",
                    if (telemetryLive) "$flows relays · ${agg?.activeRelays ?: 0L} active" else "0",
                )
            }
        }

        // ------------------------------------------------------------------
        // Routing pipeline (two planes)
        // ------------------------------------------------------------------
        item {
            SpCard {
                CardHeader(title = "Routing pipeline") {
                    SpChip("Two planes", sc.green, showDot = true)
                }
                val upstreams = if (telemetryLive) telemetry?.balancer?.upstreams.orEmpty() else emptyList()
                val strategy = if (telemetryLive) telemetry?.pool?.settings?.strategy ?: "auto" else activeProfile?.pool?.strategy ?: "auto"
                val activeUpstreams = upstreams.count { it.cooldownRemainingMs <= 0L && it.failStreak == 0 }
                val best = upstreams.minByOrNull { it.score }

                // Clone plane
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(sc.surface2)
                        .padding(12.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Eyebrow("Clone Plane", sc.accentHi, Modifier.weight(1f))
                        SpChip(strategyLabel(strategy), sc.accentHi)
                    }
                    Text("Clone Load Balancer", color = sc.text, fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
                    Text(
                        text = "${upstreams.size} upstreams · $activeUpstreams healthy · $flows active relays",
                        color = sc.muted,
                        fontSize = 11.5.sp,
                        modifier = Modifier.padding(top = 2.dp, bottom = 4.dp),
                    )
                    upstreams.forEach { up ->
                        val dotColor = when {
                            up.cooldownRemainingMs > 0L -> sc.red
                            up.failStreak > 0 -> sc.amber
                            else -> sc.green
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(
                                Modifier
                                    .size(7.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(dotColor)
                            )
                            Text(
                                text = up.id,
                                color = sc.text,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = if (up.cooldownRemainingMs > 0L) "cool ${up.cooldownRemainingMs / 1000}s" else "${formatRtt(up.ewmaHandshakeMs)}",
                                color = sc.muted,
                                fontSize = 11.sp,
                                maxLines = 1,
                            )
                            Text(
                                text = "${up.activeRelays} conn",
                                color = sc.text,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                modifier = Modifier.width(52.dp),
                            )
                        }
                    }
                    if (upstreams.isEmpty()) {
                        Text(
                            text = if (connected) "No upstreams registered yet." else "Connect to see live clone routing.",
                            color = sc.muted,
                            fontSize = 11.5.sp,
                            modifier = Modifier.padding(vertical = 4.dp),
                        )
                    }
                    SpNote(
                        text = if (best != null) {
                            "Best ${best.id} (${formatRtt(best.ewmaHandshakeMs)}) · ${fmtScore(best.score)} score"
                        } else {
                            "Last pick: —"
                        },
                        modifier = Modifier.padding(top = 8.dp),
                    )
                    Spacer(Modifier.height(8.dp))
                    LinkButton("Open clones →", onClick = { onNavigate(Routes.CLONES) })
                }

                Spacer(Modifier.height(10.dp))

                // Resolver plane
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(sc.surface2)
                        .padding(12.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Eyebrow("Resolver Plane", sc.accentHi, Modifier.weight(1f))
                        SpChip("Shared", sc.green, showDot = true)
                    }
                    Text("Shared Resolver Pool", color = sc.text, fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
                    val healthy = poolResolvers.count { it.state == "healthy" }
                    val degraded = poolResolvers.count { it.state == "degraded" }
                    val quarantined = poolResolvers.count { it.state == "quarantined" || it.state == "probing" }
                    val active = poolResolvers.count { it.state == "healthy" || it.state == "degraded" }
                    Text(
                        text = "$active/${poolResolvers.size} active · $healthy healthy · $degraded degraded · $quarantined backoff",
                        color = sc.muted,
                        fontSize = 11.5.sp,
                        modifier = Modifier.padding(top = 2.dp, bottom = 4.dp),
                    )
                    poolResolvers.take(6).forEachIndexed { index, r ->
                        val barColor = when (r.state) {
                            "degraded" -> sc.amber
                            "quarantined", "probing" -> sc.red
                            else -> sc.accentHi
                        }
                        val fraction = when (r.state) {
                            "healthy", "degraded" -> if (maxCapacity > 0.0) {
                                (r.capacityQps / maxCapacity).toFloat()
                            } else 0.6f
                            else -> 0.05f
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = r.id.ifBlank { r.addr },
                                color = sc.text,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.width(82.dp),
                            )
                            SpBar(fraction = fraction, color = barColor, modifier = Modifier.weight(1f))
                            Text(
                                text = if (r.cooldownRemainingMs > 0L) "${r.cooldownRemainingMs / 1000}s" else formatRtt(r.ewmaRttMs),
                                color = sc.muted,
                                fontSize = 11.sp,
                                maxLines = 1,
                                modifier = Modifier.width(52.dp),
                            )
                        }
                    }
                    if (poolResolvers.isEmpty()) {
                        Text(
                            text = "No resolvers configured for this profile.",
                            color = sc.muted,
                            fontSize = 11.5.sp,
                            modifier = Modifier.padding(vertical = 4.dp),
                        )
                    }
                    val bestRes = poolResolvers.filter { it.state == "healthy" || it.state == "degraded" }
                        .minByOrNull { it.score }
                    val worstRes = poolResolvers.maxByOrNull { it.score }
                    SpNote(
                        text = if (bestRes != null && worstRes != null) {
                            "Best ${bestRes.id} (${formatRtt(bestRes.ewmaRttMs)}) · worst ${worstRes.id} (${formatRtt(worstRes.ewmaRttMs)})"
                        } else {
                            "Pool telemetry appears when connected."
                        },
                        modifier = Modifier.padding(top = 8.dp),
                    )
                    Spacer(Modifier.height(8.dp))
                    LinkButton("Open resolver pool →", onClick = { onNavigate(Routes.RESOLVERS) })
                }
            }
        }

        // ------------------------------------------------------------------
        // Recent activity
        // ------------------------------------------------------------------
        item {
            SpCard {
                CardHeader(title = "Recent activity") {
                    LinkButton("Logs →", onClick = { onNavigate(Routes.LOGS) })
                }
                val recent = recentLogs.takeLast(4).reversed()
                if (recent.isEmpty()) {
                    Text(
                        text = if (connected) "Waiting for engine events…" else "Connect to see engine activity.",
                        color = sc.muted,
                        fontSize = 11.5.sp,
                    )
                } else {
                    recent.forEach { entry ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 5.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Text(
                                text = formatTime(entry.timeMs),
                                color = sc.faint,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.5.sp,
                                modifier = Modifier.width(58.dp),
                            )
                            Text(
                                text = entry.message,
                                color = sc.text,
                                fontSize = 11.5.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(6.dp)) }
    }
}

private fun fmtScore(score: Double): String =
    if (score.isNaN() || score.isInfinite()) "—" else String.format(Locale.US, "%.2f", score)
