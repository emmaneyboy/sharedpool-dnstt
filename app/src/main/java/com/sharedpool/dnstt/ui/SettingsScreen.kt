package com.sharedpool.dnstt.ui

import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sharedpool.dnstt.core.BalancerConfig
import com.sharedpool.dnstt.core.CoreActions
import com.sharedpool.dnstt.core.EngineBridge
import com.sharedpool.dnstt.core.PoolSettings
import com.sharedpool.dnstt.core.UdpgwNative
import com.sharedpool.dnstt.core.balancerStrategyLabel
import com.sharedpool.dnstt.core.messageOr
import com.sharedpool.dnstt.core.strategyLabel
import com.sharedpool.dnstt.data.ProfileStore
import com.sharedpool.dnstt.data.TunSettings
import com.sharedpool.dnstt.ui.theme.LocalSpColors
import com.sharedpool.dnstt.ui.theme.LocalThemeToggle
import com.sharedpool.dnstt.vpn.HevConfig
import com.sharedpool.dnstt.vpn.RuntimeState
import com.sharedpool.dnstt.vpn.VpnPhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private data class AppEntry(val packageName: String, val label: String)

@Composable
fun SettingsScreen(store: ProfileStore, onMessage: (String) -> Unit) {
    val context = LocalContext.current
    val sc = LocalSpColors.current
    val profiles by store.profiles.collectAsStateWithLifecycle()
    val activeId by store.activeProfileId.collectAsStateWithLifecycle()
    val runtime by RuntimeState.runtime.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val activeProfile = profiles.firstOrNull { it.id == activeId } ?: profiles.firstOrNull()

    if (activeProfile == null) {
        EmptyState("No active profile.")
        return
    }

    // Drafts are keyed on the active profile so switching profiles discards
    // unapplied edits and loads the newly active profile's settings.
    var pool by remember(activeProfile.id) { mutableStateOf(activeProfile.pool) }
    var balancer by remember(activeProfile.id) { mutableStateOf(activeProfile.balancer) }
    var tun by remember(activeProfile.id) { mutableStateOf(activeProfile.tun) }

    var saving by remember { mutableStateOf(false) }
    var category by remember { mutableStateOf("vpn") }
    var pickerOpen by remember { mutableStateOf(false) }
    var selfTestResult by remember { mutableStateOf<String?>(null) }
    var engineFacts by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        engineFacts = withContext(Dispatchers.IO) { loadEngineFacts() }
    }

    val connected = runtime.phase == VpnPhase.RUNNING
    val strategies = PoolSettings.STRATEGIES.map { it to strategyLabel(it) }
    val splitModes = listOf(
        TunSettings.SPLIT_OFF to "Off — route all apps",
        TunSettings.SPLIT_ALLOW to "Allow only selected apps",
        TunSettings.SPLIT_DISALLOW to "Exclude selected apps",
    )

    fun save() {
        if (saving) return
        val poolError = validatePoolSettings(pool)
        if (poolError != null) {
            onMessage(poolError)
            return
        }
        val balError = validateBalancerSettings(balancer)
        if (balError != null) {
            onMessage(balError)
            return
        }
        val tunError = HevConfig.validateTun(tun)
        if (tunError != null) {
            onMessage(tunError)
            return
        }
        scope.launch {
            saving = true
            val result = withContext(Dispatchers.IO) {
                CoreActions.savePoolSettings(store, pool, tun = tun, balancer = balancer)
            }
            saving = false
            result.onSuccess {
                onMessage(
                    if (connected) {
                        "Pool policy applied live. Balancer and TUN/HEV changes take effect after reconnect."
                    } else {
                        "Settings saved to ${it.name}"
                    }
                )
            }.onFailure { onMessage("Could not save settings: ${it.messageOr()}") }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            PageHeader(title = "Settings", subtitle = "VpnService, proxies & transport") {
                SpButton(
                    text = if (saving) "Saving…" else "Apply",
                    onClick = { save() },
                    enabled = !saving,
                    small = true,
                    variant = SpButtonVariant.Primary,
                )
            }
        }
        item {
            FilterChipsRow(
                options = listOf(
                    "vpn" to "Connection & VPN",
                    "pool" to "Pool & transport",
                    "balancer" to "Balancer",
                    "udp" to "UDP & diagnostics",
                    "appearance" to "Appearance",
                ),
                selected = category,
                onSelect = { category = it },
            )
        }
        if (connected) {
            item {
                SpNote("Connected: pool policy applies live. Balancer, TUN, split-tunnel and IPv6 changes take effect after reconnect.")
            }
        }
        if (category == "vpn") item {
            SectionCard(title = "Active profile") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = activeProfile.name,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "${activeProfile.clones.size} clones · ${activeProfile.resolvers.size} resolvers",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Pill(
                        if (connected) "Connected" else "Disconnected",
                        stateColor(if (connected) "connected" else "idle"),
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Settings are stored per profile. Pool policy (strategy, duplication, backoff, thresholds) is applied live to the running core when connected; balancer and TUN/HEV fields require a reconnect.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // ------------------------------------------------------------------
        // Resolver pool policy
        // ------------------------------------------------------------------
        if (category == "pool") item {
            SectionCard(title = "Resolver pool policy") {
                Selector(
                    label = "Routing strategy",
                    selectedText = strategyLabel(pool.strategy),
                    options = strategies,
                    onSelect = { pool = pool.copy(strategy = it) },
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = when (pool.strategy) {
                        "auto" -> "Scores resolvers by EWMA RTT, capacity estimate and health; keeps the current resolver while it stays within the hysteresis band to avoid flapping."
                        "lowest_latency" -> "Always dispatch to the eligible resolver with the lowest EWMA RTT."
                        "weighted" -> "Random selection proportional to per-resolver weight and health."
                        "round_robin" -> "Rotate through eligible resolvers in insertion order."
                        else -> ""
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))

                ToggleRow(
                    title = "Query duplication",
                    subtitle = "Send a second copy of a slow query to another eligible resolver. Strictly guarded by a token bucket so it can never flood resolvers.",
                    checked = pool.duplication,
                    onCheckedChange = { pool = pool.copy(duplication = it) },
                )
                if (pool.duplication) {
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        DoubleField(
                            label = "Duplication QPS cap",
                            value = pool.duplicationQps,
                            onChange = { pool = pool.copy(duplicationQps = it) },
                            supporting = "(0, 1000]",
                            modifier = Modifier.weight(1f),
                        )
                        IntField(
                            label = "Burst budget",
                            value = pool.duplicationBurst,
                            onChange = { pool = pool.copy(duplicationBurst = it) },
                            supporting = "1–1000 tokens",
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    IntField(
                        label = "Query timeout (ms)",
                        value = pool.queryTimeoutMs,
                        onChange = { pool = pool.copy(queryTimeoutMs = it) },
                        supporting = "100–60000",
                        modifier = Modifier.weight(1f),
                    )
                    IntField(
                        label = "Timeout threshold",
                        value = pool.timeoutThreshold,
                        onChange = { pool = pool.copy(timeoutThreshold = it) },
                        supporting = "1–100",
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    LongField(
                        label = "Backoff base (ms)",
                        value = pool.backoffBaseMs,
                        onChange = { pool = pool.copy(backoffBaseMs = it) },
                        supporting = "100–3600000",
                        modifier = Modifier.weight(1f),
                    )
                    LongField(
                        label = "Backoff max (ms)",
                        value = pool.backoffMaxMs,
                        onChange = { pool = pool.copy(backoffMaxMs = it) },
                        supporting = ">= base, <= 86400000",
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    DoubleField(
                        label = "Backoff jitter",
                        value = pool.backoffJitter,
                        onChange = { pool = pool.copy(backoffJitter = it) },
                        supporting = "0.0–1.0 symmetric",
                        modifier = Modifier.weight(1f),
                    )
                    IntField(
                        label = "Failure threshold",
                        value = pool.failureThreshold,
                        onChange = { pool = pool.copy(failureThreshold = it) },
                        supporting = "1–100",
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    DoubleField(
                        label = "EWMA alpha",
                        value = pool.ewmaAlpha,
                        onChange = { pool = pool.copy(ewmaAlpha = it) },
                        supporting = "(0, 1]",
                        modifier = Modifier.weight(1f),
                    )
                    DoubleField(
                        label = "Auto hysteresis",
                        value = pool.hysteresis,
                        onChange = { pool = pool.copy(hysteresis = it) },
                        supporting = "0.0–1.0",
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(8.dp))
                DoubleField(
                    label = "Initial RTT estimate (ms)",
                    value = pool.initialRttMs,
                    onChange = { pool = pool.copy(initialRttMs = it) },
                    supporting = "1–10000; used before a resolver has samples",
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                IntField(
                    label = "Transport workers per clone",
                    value = pool.transportWorkers,
                    onChange = { pool = pool.copy(transportWorkers = it) },
                    supporting = "1–64 DNS queries in flight. Lower it if resolvers time out. Reconnect to apply.",
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))
                ToggleRow(
                    title = "TCP_NODELAY",
                    subtitle = "Turn off Nagle's algorithm on the local TCP sockets between HEV, the balancer and the clone SOCKS listeners. Keep on for lowest latency. Reconnect to apply.",
                    checked = pool.tcpNoDelay,
                    onCheckedChange = { pool = pool.copy(tcpNoDelay = it) },
                )
                Spacer(Modifier.height(4.dp))
                ToggleRow(
                    title = "KCP low-latency mode",
                    subtitle = "Use aggressive KCP resend timing (nodelay, 10 ms flush, resend 2, congestion window off) instead of the conservative dnstt defaults. Lower latency on stable links; may send more duplicate DNS queries on jittery links. Reconnect to apply.",
                    checked = pool.kcpLowLatency,
                    onCheckedChange = { pool = pool.copy(kcpLowLatency = it) },
                )
                Spacer(Modifier.height(8.dp))
                IntField(
                    label = "KCP window size (segments)",
                    value = pool.kcpWindowSize,
                    onChange = { pool = pool.copy(kcpWindowSize = it) },
                    supporting = "8–256; default 64. Larger windows keep more data in flight on high-latency links. Reconnect to apply.",
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    IntField(
                        label = "Send buffer (bytes)",
                        value = pool.sendBufferBytes,
                        onChange = { pool = pool.copy(sendBufferBytes = it) },
                        supporting = "4096–8388608; default 262144",
                        modifier = Modifier.weight(1f),
                    )
                    IntField(
                        label = "Receive buffer (bytes)",
                        value = pool.recvBufferBytes,
                        onChange = { pool = pool.copy(recvBufferBytes = it) },
                        supporting = "4096–8388608; default 262144",
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Buffer sizes apply to the local TCP sockets between HEV, the balancer and the clone SOCKS listeners. Reconnect to apply.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                ToggleRow(
                    title = "Enable mux (smux)",
                    subtitle = "Multiplex SSH streams over one tunnel with smux v2. Turn off to run the SSH connection directly over Noise/KCP. Reconnect to apply.",
                    checked = pool.muxEnabled,
                    onCheckedChange = { pool = pool.copy(muxEnabled = it) },
                )
                if (pool.muxEnabled) {
                    Spacer(Modifier.height(8.dp))
                    IntField(
                        label = "Mux stream buffer (KiB)",
                        value = pool.smuxStreamBufferKb,
                        onChange = { pool = pool.copy(smuxStreamBufferKb = it) },
                        supporting = "16–8192; default 1024. Per-stream smux buffer. Reconnect to apply.",
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    IntField(
                        label = "TCP concurrency",
                        value = pool.tcpConcurrency,
                        onChange = { pool = pool.copy(tcpConcurrency = it) },
                        supporting = "0 = unlimited; per clone",
                        modifier = Modifier.weight(1f),
                    )
                    IntField(
                        label = "UDP concurrency",
                        value = pool.udpConcurrency,
                        onChange = { pool = pool.copy(udpConcurrency = it) },
                        supporting = "0 = unlimited; per clone",
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Limits the number of simultaneous TCP streams and UDP-in-TCP sessions each clone carries. New streams over the limit are rejected so one clone does not starve the others.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                ToggleRow(
                    title = "Reject QUIC (UDP 443)",
                    subtitle = "Drop UDP port 443 so apps fall back to TCP/HTTPS. Helps when UDP-over-TCP tunnels handle QUIC poorly. Read when a UDP session starts.",
                    checked = pool.rejectQuic,
                    onCheckedChange = { pool = pool.copy(rejectQuic = it) },
                )
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        pool = PoolSettings()
                        balancer = BalancerConfig()
                        onMessage("Drafts reset to core defaults — tap Save to apply")
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Reset pool & balancer drafts to defaults") }
            }
        }

        // ------------------------------------------------------------------
        // Local SOCKS5 balancer
        // ------------------------------------------------------------------
        if (category == "balancer") item {
            SectionCard(title = "Local SOCKS5 balancer") {
                Text(
                    text = "Aggregates all connected clones behind a loopback SOCKS5 listener for hev-socks5-tunnel. Changes apply on the next connection.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                Selector(
                    label = "Balancer strategy",
                    selectedText = balancerStrategyLabel(balancer.strategy),
                    options = BalancerConfig.STRATEGIES.map { it to balancerStrategyLabel(it) },
                    onSelect = { balancer = balancer.copy(strategy = it) },
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = when (balancer.strategy) {
                        "auto" -> "Orders clones by a score of handshake latency, health and active relays."
                        "lowest_latency" -> "Starts with the clone that has the lowest EWMA handshake latency."
                        "round_robin" -> "Rotates the starting clone for each new request in registration order."
                        "least_connections" -> "Starts with the clone that has the fewest active relays."
                        "random" -> "Picks a random starting clone for each new request."
                        else -> ""
                    } + " Health cooldowns and hedged failover still apply to every method.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = balancer.listenAddr,
                    onValueChange = { balancer = balancer.copy(listenAddr = it) },
                    label = { Text("Listen address (loopback only)") },
                    supportingText = { Text("127.0.0.1:0 picks a free port (recommended). Non-loopback binds are rejected.") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    IntField(
                        label = "Hedge delay (ms)",
                        value = balancer.hedgeDelayMs,
                        onChange = { balancer = balancer.copy(hedgeDelayMs = it) },
                        supporting = "10–10000",
                        modifier = Modifier.weight(1f),
                    )
                    IntField(
                        label = "Max attempts",
                        value = balancer.maxAttempts,
                        onChange = { balancer = balancer.copy(maxAttempts = it) },
                        supporting = "1–8 clones per request",
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    IntField(
                        label = "Dial timeout (ms)",
                        value = balancer.dialTimeoutMs,
                        onChange = { balancer = balancer.copy(dialTimeoutMs = it) },
                        supporting = "200–60000",
                        modifier = Modifier.weight(1f),
                    )
                    IntField(
                        label = "Stall timeout (ms)",
                        value = balancer.stallTimeoutMs,
                        onChange = { balancer = balancer.copy(stallTimeoutMs = it) },
                        supporting = "-1 disables; 1000–600000",
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    IntField(
                        label = "Cooldown base (ms)",
                        value = balancer.cooldownBaseMs,
                        onChange = { balancer = balancer.copy(cooldownBaseMs = it) },
                        supporting = "100–600000",
                        modifier = Modifier.weight(1f),
                    )
                    IntField(
                        label = "Cooldown max (ms)",
                        value = balancer.cooldownMaxMs,
                        onChange = { balancer = balancer.copy(cooldownMaxMs = it) },
                        supporting = ">= base, <= 3600000",
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "A stalled CONNECT relay (client bytes pending with no upstream progress for the stall timeout) is closed and the upstream is penalized with exponential cooldown. Failed or slow primary dials are hedged to the next-best clone after the hedge delay; the first successful handshake wins and its SOCKS reply is normalised to 0.0.0.0:0 so HEV ignores the upstream-specific bind address.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // ------------------------------------------------------------------
        // TUN / HEV / leak protection / split tunnel
        // ------------------------------------------------------------------
        if (category == "vpn") item {
            SectionCard(title = "TUN, HEV & leak protection") {
                IntField(
                    label = "TUN MTU",
                    value = tun.mtu,
                    onChange = { tun = tun.copy(mtu = it) },
                    supporting = "1280–1500; 1400 recommended for mobile networks and DNS-tunnel overhead",
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = tun.ipv4Address,
                    onValueChange = { tun = tun.copy(ipv4Address = it) },
                    label = { Text("TUN IPv4 gateway (/30)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                Selector(
                    label = "DNS mode",
                    selectedText = if (tun.usesHevMapdns) "HEV mapdns (virtual DNS)" else "Standard DNS (8.8.8.8, 8.8.4.4)",
                    options = listOf(
                        TunSettings.DNS_MODE_HEV to "HEV mapdns (virtual DNS)",
                        TunSettings.DNS_MODE_STANDARD to "Standard DNS (8.8.8.8, 8.8.4.4)",
                    ),
                    onSelect = { tun = tun.copy(dnsMode = it) },
                )
                Spacer(Modifier.height(8.dp))
                if (tun.usesHevMapdns) {
                    OutlinedTextField(
                        value = tun.dnsAddress,
                        onValueChange = { tun = tun.copy(dnsAddress = it) },
                        label = { Text("Virtual DNS address (mapdns listener)") },
                        supportingText = { Text("Must be gateway + 1 inside the same /30, e.g. 198.18.0.1 → 198.18.0.2. Android is only told this DNS server; DNS never leaks.") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = tun.mapdnsNetwork,
                            onValueChange = { tun = tun.copy(mapdnsNetwork = it) },
                            label = { Text("mapdns network") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = tun.mapdnsNetmask,
                            onValueChange = { tun = tun.copy(mapdnsNetmask = it) },
                            label = { Text("mapdns netmask") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "HEV mapdns intercepts DNS to the virtual DNS address and replaces answers with synthetic IPs from the mapdns network (default 100.64.0.0/10). Clones resolve those names through the shared resolver pool before handing IP literals to badvpn udpgw.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = tun.dnsServer1,
                            onValueChange = { tun = tun.copy(dnsServer1 = it) },
                            label = { Text("DNS server 1") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = tun.dnsServer2,
                            onValueChange = { tun = tun.copy(dnsServer2 = it) },
                            label = { Text("DNS server 2") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "HEV mapdns is off. Android uses these DNS servers directly (default 8.8.8.8 and 8.8.4.4). DNS packets still travel inside the tunnel through SOCKS5 UDP-over-TCP to badvpn udpgw, so they never leak. Server 2 can be empty.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(10.dp))
                ToggleRow(
                    title = "IPv6 leak protection",
                    subtitle = "Adds the IPv6 address and a default IPv6 route so IPv6 traffic is captured and carried through the tunnel instead of bypassing it. Turning this off is not recommended.",
                    checked = tun.ipv6LeakProtection,
                    onCheckedChange = { tun = tun.copy(ipv6LeakProtection = it) },
                )
                if (tun.ipv6LeakProtection) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = tun.ipv6Address,
                        onValueChange = { tun = tun.copy(ipv6Address = it) },
                        label = { Text("TUN IPv6 address (/64)") },
                        supportingText = { Text("For example fc00::1. HEV advertises it to the TUN stack.") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Spacer(Modifier.height(10.dp))
                Selector(
                    label = "Split tunneling",
                    selectedText = splitModes.firstOrNull { it.first == tun.splitTunnelMode }?.second
                        ?: TunSettings.splitModeLabel(tun.splitTunnelMode),
                    options = splitModes,
                    onSelect = { tun = tun.copy(splitTunnelMode = it) },
                )
                if (tun.splitTunnelMode != TunSettings.SPLIT_OFF) {
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = if (tun.splitTunnelMode == TunSettings.SPLIT_ALLOW) "Allowed apps" else "Apps bypassing the VPN",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = if (tun.splitPackages.isEmpty()) "No apps selected" else "${tun.splitPackages.size} selected",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (tun.splitTunnelMode == TunSettings.SPLIT_ALLOW && tun.splitPackages.isEmpty()) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                        OutlinedButton(onClick = { pickerOpen = true }) { Text("Choose apps") }
                    }
                    if (tun.splitPackages.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = tun.splitPackages.joinToString(", "),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = "Split tunneling is applied when the TUN interface is established; reconnect to apply changes. This app's own package is always excluded from the disallow list so protected underlay sockets keep working.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // ------------------------------------------------------------------
        // UDPGW defaults
        // ------------------------------------------------------------------
        if (category == "udp") item {
            SectionCard(title = "UDP gateway defaults") {
                Text(
                    text = "Offered as defaults when adding a clone. Existing clones keep their own udpgw endpoint (editable per clone in Profiles & Clones). Each clone reaches udpgw through its SSH direct-tcpip channel, so the host is from the SSH server's perspective.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = tun.udpgwHost,
                        onValueChange = { tun = tun.copy(udpgwHost = it) },
                        label = { Text("Default udpgw host") },
                        singleLine = true,
                        modifier = Modifier.weight(1.4f),
                    )
                    IntField(
                        label = "Port",
                        value = tun.udpgwPort,
                        onChange = { tun = tun.copy(udpgwPort = it) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // ------------------------------------------------------------------
        // Save + diagnostics
        // ------------------------------------------------------------------
        item {
            Button(
                onClick = { save() },
                enabled = !saving,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
            ) {
                if (saving) {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .width(20.dp)
                            .height(20.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text("Saving…")
                } else {
                    Text("Save settings", fontWeight = FontWeight.SemiBold)
                }
            }
            if (connected) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Connected: pool policy is pushed live immediately; balancer, TUN, split-tunnel and IPv6 changes need a reconnect (Cockpit → switch profile or disconnect/connect).",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (category == "appearance") item {
            SectionCard(title = "Appearance") {
                val toggleTheme = LocalThemeToggle.current
                ToggleRow(
                    title = "Light theme",
                    subtitle = "Switch between the dark teal cockpit and the light palette. The top-bar button does the same.",
                    checked = !sc.isDark,
                    onCheckedChange = { toggleTheme() },
                )
            }
        }
        if (category == "udp") item {
            SectionCard(title = "Diagnostics") {
                KeyValueLine("Go core", EngineBridge.version())
                KeyValueLine("Engine", engineFacts ?: "—")
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        selfTestResult = UdpgwNative.selfTest().fold(
                            onSuccess = { "PASS — $it" },
                            onFailure = { "FAIL — ${it.messageOr()}" },
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Run UDPGW native codec self-test") }
                selfTestResult?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (it.startsWith("PASS")) stateColor("healthy") else MaterialTheme.colorScheme.error,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "The self-test checks the C JNI codec (libbadvpn-udpgw-jni.so) against the badvpn wire format and an independent Kotlin vector. It runs fully offline.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item { Spacer(Modifier.height(8.dp)) }
    }

    if (pickerOpen) {
        AppPickerDialog(
            selected = tun.splitPackages,
            onDismiss = { pickerOpen = false },
            onConfirm = { packages ->
                tun = tun.copy(splitPackages = packages)
                pickerOpen = false
                onMessage("${packages.size} app(s) selected — tap Save settings to store")
            },
        )
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(10.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun KeyValueLine(key: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
    ) {
        Text(
            text = key,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(92.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f),
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun loadEngineFacts(): String {
    val raw = EngineBridge.defaultsJson() ?: return "defaults unavailable"
    return runCatching {
        val o = JSONObject(raw)
        val poolObj = o.optJSONObject("pool")
        val balObj = o.optJSONObject("balancer")
        val tunObj = o.optJSONObject("tun")
        "defaults: strategy=${poolObj?.optString("strategy").orEmpty()} · hedge=${balObj?.optInt("hedgeDelayMs", 0) ?: 0} ms · mtu=${tunObj?.optInt("mtu", 0) ?: 0} · dupQps=${poolObj?.optDouble("duplicationQps", 0.0) ?: 0.0}"
    }.getOrDefault("defaults unavailable")
}

private fun validatePoolSettings(p: PoolSettings): String? {
    if (p.strategy !in PoolSettings.STRATEGIES) return "Choose a valid routing strategy."
    if (!p.duplicationQps.isFinite() || p.duplicationQps <= 0.0 || p.duplicationQps > 1000.0) {
        return "Duplication QPS cap must be in (0, 1000]."
    }
    if (p.duplicationBurst !in 1..1000) return "Duplication burst must be in 1–1000."
    if (p.queryTimeoutMs !in 100..60000) return "Query timeout must be in 100–60000 ms."
    if (p.backoffBaseMs !in 100L..3_600_000L) return "Backoff base must be in 100–3600000 ms."
    if (p.backoffMaxMs < p.backoffBaseMs || p.backoffMaxMs > 86_400_000L) {
        return "Backoff max must be >= backoff base and <= 86400000 ms."
    }
    if (!p.backoffJitter.isFinite() || p.backoffJitter < 0.0 || p.backoffJitter > 1.0) {
        return "Backoff jitter must be in 0.0–1.0."
    }
    if (p.timeoutThreshold !in 1..100) return "Timeout threshold must be in 1–100."
    if (p.failureThreshold !in 1..100) return "Failure threshold must be in 1–100."
    if (!p.ewmaAlpha.isFinite() || p.ewmaAlpha <= 0.0 || p.ewmaAlpha > 1.0) {
        return "EWMA alpha must be in (0, 1]."
    }
    if (!p.hysteresis.isFinite() || p.hysteresis < 0.0 || p.hysteresis > 1.0) {
        return "Auto hysteresis must be in 0.0–1.0."
    }
    if (!p.initialRttMs.isFinite() || p.initialRttMs < 1.0 || p.initialRttMs > 10000.0) {
        return "Initial RTT estimate must be in 1–10000 ms."
    }
    if (p.transportWorkers !in 1..64) return "Transport workers must be in 1–64."
    if (p.sendBufferBytes !in 4096..8_388_608) return "Send buffer must be in 4096–8388608 bytes."
    if (p.recvBufferBytes !in 4096..8_388_608) return "Receive buffer must be in 4096–8388608 bytes."
    if (p.muxEnabled && p.smuxStreamBufferKb !in 16..8192) {
        return "Mux stream buffer must be in 16–8192 KiB."
    }
    if (p.kcpWindowSize !in 8..256) return "KCP window size must be in 8–256 segments."
    if (p.tcpConcurrency !in 0..4096) return "TCP concurrency must be 0 (unlimited) or in 1–4096."
    if (p.udpConcurrency !in 0..4096) return "UDP concurrency must be 0 (unlimited) or in 1–4096."
    return null
}

private fun validateBalancerSettings(b: BalancerConfig): String? {
    if (b.strategy !in BalancerConfig.STRATEGIES) return "Choose a valid balancer strategy."
    val addr = b.listenAddr.trim()
    val idx = addr.lastIndexOf(':')
    if (idx <= 0 || idx == addr.length - 1) return "Balancer listen address must be host:port (for example 127.0.0.1:0)."
    val host = addr.substring(0, idx)
    if (host != "127.0.0.1" && host != "localhost") {
        return "Balancer must bind to loopback (127.0.0.1) so it is never exposed on the network."
    }
    val port = addr.substring(idx + 1).toIntOrNull()
    if (port == null || port !in 0..65535) return "Balancer listen port must be 0 (auto) or 1–65535."
    if (b.hedgeDelayMs !in 10..10000) return "Hedge delay must be in 10–10000 ms."
    if (b.stallTimeoutMs != -1 && b.stallTimeoutMs !in 1000..600000) {
        return "Stall timeout must be -1 (disabled) or in 1000–600000 ms."
    }
    if (b.maxAttempts !in 1..8) return "Max attempts must be in 1–8."
    if (b.cooldownBaseMs !in 100..600000) return "Cooldown base must be in 100–600000 ms."
    if (b.cooldownMaxMs < b.cooldownBaseMs || b.cooldownMaxMs > 3600000) {
        return "Cooldown max must be >= cooldown base and <= 3600000 ms."
    }
    if (b.dialTimeoutMs !in 200..60000) return "Balancer dial timeout must be in 200–60000 ms."
    return null
}

@Composable
private fun AppPickerDialog(
    selected: List<String>,
    onDismiss: () -> Unit,
    onConfirm: (List<String>) -> Unit,
) {
    val context = LocalContext.current
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var apps by remember { mutableStateOf<List<AppEntry>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf(selected.toSet()) }

    LaunchedEffect(Unit) {
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val pm = context.packageManager
                val intent = Intent(Intent.ACTION_MAIN, null).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                }
                @Suppress("DEPRECATION")
                val resolved = pm.queryIntentActivities(intent, 0)
                val map = HashMap<String, String>()
                resolved.forEach { info ->
                    val pkg = info.activityInfo?.packageName ?: return@forEach
                    if (pkg == context.packageName) return@forEach
                    val label = runCatching { info.loadLabel(pm).toString() }.getOrNull()?.trim().orEmpty()
                    if (pkg !in map || label.isNotEmpty()) {
                        map[pkg] = label.ifBlank { pkg }
                    }
                }
                map.entries
                    .map { AppEntry(it.key, it.value) }
                    .sortedBy { it.label.lowercase() }
            }
        }
        result.onSuccess { apps = it; loading = false }
            .onFailure { loadError = it.messageOr(); loading = false }
    }

    val filtered = remember(apps, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) apps
        else apps.filter { it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q) }
    }

    Dialog(
        onDismissRequest = onDismiss,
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
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "Choose apps",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "${picked.size} selected · ${apps.size} launchable apps",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = onDismiss) { Text("Cancel") }
                    Spacer(Modifier.width(4.dp))
                    Button(onClick = {
                        // Preserve a deterministic order: installed order filtered
                        // by selection, then any previously stored package that is
                        // not currently launchable (kept, so uninstalled apps do
                        // not silently vanish from the list).
                        val ordered = LinkedHashSet<String>()
                        apps.forEach { if (it.packageName in picked) ordered.add(it.packageName) }
                        selected.forEach { if (it in picked) ordered.add(it) }
                        onConfirm(ordered.toList())
                    }) { Text("Done") }
                }
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("Search apps") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                )
                if (selected.any { it !in apps.map { a -> a.packageName } }) {
                    Text(
                        text = "Some saved package names are not currently launchable; they stay selected unless you untick them below or they are hidden by the search.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
                HorizontalDivider()
                when {
                    loading -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(32.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            CircularProgressIndicator()
                            Spacer(Modifier.height(10.dp))
                            Text("Loading installed apps…", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    loadError != null -> {
                        Text(
                            text = "Could not list apps: $loadError",
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                    filtered.isEmpty() -> {
                        EmptyState(
                            text = if (apps.isEmpty()) "No launchable apps found." else "No apps match \"$query\".",
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                    else -> {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            contentPadding = PaddingValues(vertical = 4.dp),
                        ) {
                            items(filtered, key = { it.packageName }) { app ->
                                val checked = app.packageName in picked
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            picked = if (checked) picked - app.packageName else picked + app.packageName
                                        }
                                        .padding(horizontal = 16.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Checkbox(
                                        checked = checked,
                                        onCheckedChange = { on ->
                                            picked = if (on) picked + app.packageName else picked - app.packageName
                                        },
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = app.label,
                                            style = MaterialTheme.typography.bodyLarge,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = app.packageName,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
