package com.sharedpool.dnstt.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sharedpool.dnstt.core.EngineBridge
import com.sharedpool.dnstt.core.UdpgwNative
import com.sharedpool.dnstt.core.formatBytes
import com.sharedpool.dnstt.core.formatRtt
import com.sharedpool.dnstt.core.messageOr
import com.sharedpool.dnstt.core.strategyLabel
import com.sharedpool.dnstt.data.ProfileStore
import com.sharedpool.dnstt.ui.theme.LocalSpColors
import com.sharedpool.dnstt.vpn.RuntimeState
import com.sharedpool.dnstt.vpn.VpnPhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale

@Composable
fun MonitorScreen(store: ProfileStore, onMessage: (String) -> Unit) {
    val sc = LocalSpColors.current
    val profiles by store.profiles.collectAsStateWithLifecycle()
    val activeId by store.activeProfileId.collectAsStateWithLifecycle()
    val runtime by RuntimeState.runtime.collectAsStateWithLifecycle()
    val telemetry by RuntimeState.telemetry.collectAsStateWithLifecycle()
    val activeProfile = profiles.firstOrNull { it.id == activeId } ?: profiles.firstOrNull()
    val connected = runtime.phase == VpnPhase.RUNNING
    val live = connected && telemetry?.running == true

    var tab by remember { mutableStateOf("bal") }
    var selfTest by remember { mutableStateOf<String?>(null) }
    var facts by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableStateOf(0) }

    LaunchedEffect(refresh) {
        facts = withContext(Dispatchers.IO) { loadDefaultsFacts() }
    }

    LazyColumn(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            PageHeader(title = "Monitor", subtitle = "Live diagnostics & reachability") {
                SpButton(
                    text = "Run diag",
                    onClick = {
                        refresh++
                        selfTest = null
                        onMessage("Diagnostics refreshed")
                    },
                    small = true,
                )
            }
        }
        item {
            FilterChipsRow(
                options = listOf(
                    "bal" to "Balancer",
                    "pool" to "Resolvers",
                    "clones" to "Clones",
                    "diag" to "Diagnostics",
                ),
                selected = tab,
                onSelect = { tab = it },
            )
        }

        when (tab) {
            "bal" -> {
                item {
                    SpCard {
                        val bal = telemetry?.balancer
                        val upstreams = if (live) bal?.upstreams.orEmpty() else emptyList()
                        CardHeader(title = "Last balancer decision") {
                            SpChip(strategyLabel(telemetry?.pool?.settings?.strategy ?: activeProfile?.pool?.strategy ?: "auto"), sc.accentHi)
                        }
                        KvRow("Listen", if (live) bal?.listenAddr.orEmpty().ifBlank { "—" } else "—", mono = true)
                        KvRow("Active relays", if (live) "${telemetry?.aggregate?.activeRelays ?: 0L}" else "—")
                        KvRow("Tx / Rx (relayed)", if (live && bal != null) "${formatBytes(bal.txBytes)} / ${formatBytes(bal.rxBytes)}" else "—")
                        KvRow("Hedge delay", "${activeProfile?.balancer?.hedgeDelayMs ?: 250} ms")
                        KvRow("Max attempts", "${activeProfile?.balancer?.maxAttempts ?: 3}")
                        KvRow("Stall timeout", "${activeProfile?.balancer?.stallTimeoutMs ?: 35000} ms")
                        Spacer(Modifier.height(6.dp))
                        if (upstreams.isEmpty()) {
                            SpNote(if (connected) "No upstreams registered yet." else "Connect to see live balancer decisions.")
                        } else {
                            upstreams.forEach { up ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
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
                                        text = "ok ${up.successes} · fail ${up.failures} · streak ${up.failStreak}",
                                        color = sc.muted,
                                        fontSize = 10.5.sp,
                                        maxLines = 1,
                                    )
                                    SpChip(
                                        text = if (up.cooldownRemainingMs > 0L) "cool ${up.cooldownRemainingMs / 1000}s" else formatRtt(up.ewmaHandshakeMs),
                                        color = if (up.cooldownRemainingMs > 0L) sc.red else sc.green,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            "pool" -> {
                item {
                    SpCard {
                        val resolvers = if (live) telemetry?.pool?.resolvers.orEmpty() else emptyList()
                        val healthy = resolvers.count { it.state == "healthy" }
                        val degraded = resolvers.count { it.state == "degraded" }
                        val quarantined = resolvers.count { it.state == "quarantined" ||
                            it.state == "probing" }
                        CardHeader(title = "Pool telemetry") {
                            SpChip(if (live) "Balancing" else "Offline", if (live) sc.green else sc.muted)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            StatTile("Active", "${resolvers.size}", Modifier.weight(1f))
                            StatTile("Healthy", "$healthy", Modifier.weight(1f), sc.green)
                            StatTile("Degraded", "$degraded", Modifier.weight(1f), sc.amber)
                            StatTile("Backoff", "$quarantined", Modifier.weight(1f), sc.red)
                        }
                        Spacer(Modifier.height(8.dp))
                        if (resolvers.isEmpty()) {
                            SpNote(if (connected) "No resolvers in the running pool." else "Connect to see live resolver health and counters.")
                        } else {
                            resolvers.forEach { r ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = r.id,
                                            color = sc.text,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = "${r.addr} · cap ${String.format(Locale.US, "%.1f", r.capacityQps)} qps · score ${String.format(Locale.US, "%.2f", r.score)}",
                                            color = sc.muted,
                                            fontSize = 10.5.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    SpChip(stateLabel(r.state), stateColor(r.state))
                                }
                            }
                        }
                    }
                }
            }
            "clones" -> {
                item {
                    SpCard {
                        CardHeader(title = "Configured clones") {
                            SpChip(
                                "${if (live) telemetry?.clones.orEmpty().count { isCloneConnected(it.state) } ?: 0 else 0}/${activeProfile?.clones?.size ?: 0}",
                                if (live) sc.green else sc.muted,
                            )
                        }
                        val configured = activeProfile?.clones.orEmpty()
                        val statuses = if (live) telemetry?.clones.orEmpty().associateBy { it.id } else emptyMap()
                        if (configured.isEmpty()) {
                            SpNote("No clones configured.")
                        } else {
                            configured.forEach { clone ->
                                val st = statuses[clone.id]
                                val state = st?.state ?: if (live) "connecting" else "offline"
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 6.dp)
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = clone.displayName,
                                            color = sc.text,
                                            fontSize = 12.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        SpChip(stateLabel(state), stateColor(state))
                                    }
                                    Text(
                                        text = "reconnects ${st?.reconnects ?: 0} · streams ${st?.activeStreams ?: 0} · MTU ${st?.tunnelMtu ?: 0} · UDP ${if (st != null) "n/a" else "—"}" +
                                            if (st?.lastError?.isNotBlank() == true) " · err: ${st.lastError}" else "",
                                        color = sc.muted,
                                        fontSize = 10.5.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            else -> {
                item {
                    SpCard {
                        CardHeader(title = "Diagnostics") {
                            SpChip(runtime.phase.name.lowercase().replaceFirstChar { it.uppercase() }, stateColor(runtime.phase.name))
                        }
                        KvRow("Go core", EngineBridge.version())
                        KvRow("Runtime", runtime.phase.name.lowercase().replaceFirstChar { it.uppercase() })
                        KvRow("TUN established", if (runtime.tunEstablished) "Yes (${runtime.mtu} MTU)" else "No")
                        KvRow("hev-socks5-tunnel", if (runtime.hevRunning) "Running" else "Stopped")
                        KvRow("SOCKS5 port", if (runtime.socksPort > 0) runtime.socksPort.toString() else "—")
                        KvRow("Balancer listen", runtime.listenAddr.ifBlank { "—" }, mono = true)
                        KvRow("Defaults", facts ?: "Loading…")
                        if (runtime.error.isNotBlank()) {
                            SpNote(runtime.error, warn = true, modifier = Modifier.padding(top = 8.dp))
                        }
                    }
                }
                item {
                    SpCard {
                        CardHeader(title = "UDPGW native codec self-test")
                        SpNote("Checks the C JNI codec (libbadvpn-udpgw-jni.so) against the badvpn wire format and an independent Kotlin vector. Runs fully offline.")
                        Spacer(Modifier.height(8.dp))
                        SpButton(
                            text = "Run self-test",
                            onClick = {
                                selfTest = UdpgwNative.selfTest().fold(
                                    onSuccess = { "PASS — $it" },
                                    onFailure = { "FAIL — ${it.messageOr()}" },
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        selfTest?.let { result ->
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = result,
                                color = if (result.startsWith("PASS")) sc.green else sc.red,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(6.dp)) }
    }
}

private fun loadDefaultsFacts(): String {
    val raw = EngineBridge.defaultsJson() ?: return "defaults unavailable"
    return runCatching {
        val o = JSONObject(raw)
        val pool = o.optJSONObject("pool")
        val bal = o.optJSONObject("balancer")
        val tun = o.optJSONObject("tun")
        "strategy ${pool?.optString("strategy").orEmpty()} · workers ${pool?.optInt("transportWorkers", 0) ?: 0} · hedge ${bal?.optInt("hedgeDelayMs", 0) ?: 0} ms · mtu ${tun?.optInt("mtu", 0) ?: 0}"
    }.getOrDefault("defaults unavailable")
}
