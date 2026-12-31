package com.sharedpool.dnstt.core

import org.json.JSONArray
import org.json.JSONObject

// ---------------------------------------------------------------------------
// org.json helpers. Android's bundled org.json has no Kotlin extensions; these
// keep null handling explicit so omitted Go `omitempty` fields use defaults.
// ---------------------------------------------------------------------------

fun JSONObject.str(name: String, def: String = ""): String =
    if (!has(name) || isNull(name)) def else optString(name, def)

fun JSONObject.int(name: String, def: Int = 0): Int =
    if (!has(name) || isNull(name)) def else optInt(name, def)

fun JSONObject.long(name: String, def: Long = 0L): Long =
    if (!has(name) || isNull(name)) def else optLong(name, def)

fun JSONObject.dbl(name: String, def: Double = 0.0): Double =
    if (!has(name) || isNull(name)) def else optDouble(name, def)

fun JSONObject.bool(name: String, def: Boolean = false): Boolean =
    if (!has(name) || isNull(name)) def else optBoolean(name, def)

fun JSONArray.objectList(): List<JSONObject> {
    val out = ArrayList<JSONObject>(length())
    for (i in 0 until length()) {
        optJSONObject(i)?.let { out.add(it) }
    }
    return out
}

fun JSONArray.stringList(): List<String> {
    val out = ArrayList<String>(length())
    for (i in 0 until length()) {
        if (!isNull(i)) out.add(optString(i, ""))
    }
    return out
}

fun JSONObject.obj(name: String): JSONObject? =
    if (!has(name) || isNull(name)) null else optJSONObject(name)

fun JSONObject.arr(name: String): JSONArray =
    if (!has(name) || isNull(name)) JSONArray() else optJSONArray(name) ?: JSONArray()

private fun JSONArray.putAllStrings(values: List<String>): JSONArray {
    values.forEach { put(it) }
    return this
}

// ---------------------------------------------------------------------------
// Pool settings and snapshots
// ---------------------------------------------------------------------------

data class PoolSettings(
    val strategy: String = "auto",
    val duplication: Boolean = false,
    val duplicationQps: Double = 2.0,
    val duplicationBurst: Int = 4,
    val queryTimeoutMs: Int = 3000,
    val backoffBaseMs: Long = 2000L,
    val backoffMaxMs: Long = 300000L,
    val backoffJitter: Double = 0.20,
    val timeoutThreshold: Int = 2,
    val failureThreshold: Int = 2,
    val ewmaAlpha: Double = 0.25,
    val hysteresis: Double = 0.15,
    val initialRttMs: Double = 180.0,
    val transportWorkers: Int = 32,
    val tcpNoDelay: Boolean = true,
    val kcpLowLatency: Boolean = false,
    val sendBufferBytes: Int = 262144,
    val recvBufferBytes: Int = 262144,
    val muxEnabled: Boolean = true,
    val smuxStreamBufferKb: Int = 1024,
    val kcpWindowSize: Int = 64,
    val tcpConcurrency: Int = 0,
    val udpConcurrency: Int = 0,
    val rejectQuic: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("strategy", strategy)
        put("duplication", duplication)
        put("duplicationQps", duplicationQps)
        put("duplicationBurst", duplicationBurst)
        put("queryTimeoutMs", queryTimeoutMs)
        put("backoffBaseMs", backoffBaseMs)
        put("backoffMaxMs", backoffMaxMs)
        put("backoffJitter", backoffJitter)
        put("timeoutThreshold", timeoutThreshold)
        put("failureThreshold", failureThreshold)
        put("ewmaAlpha", ewmaAlpha)
        put("hysteresis", hysteresis)
        put("initialRttMs", initialRttMs)
        put("transportWorkers", transportWorkers)
        put("tcpNoDelay", tcpNoDelay)
        put("kcpLowLatency", kcpLowLatency)
        put("sendBufferBytes", sendBufferBytes)
        put("recvBufferBytes", recvBufferBytes)
        put("muxEnabled", muxEnabled)
        put("smuxStreamBufferKb", smuxStreamBufferKb)
        put("kcpWindowSize", kcpWindowSize)
        put("tcpConcurrency", tcpConcurrency)
        put("udpConcurrency", udpConcurrency)
        put("rejectQuic", rejectQuic)
    }

    companion object {
        val STRATEGIES = listOf("auto", "lowest_latency", "weighted", "round_robin")
        val DEFAULT = PoolSettings()

        fun fromJson(o: JSONObject): PoolSettings {
            val d = DEFAULT
            return PoolSettings(
                strategy = o.str("strategy", d.strategy),
                duplication = o.bool("duplication", d.duplication),
                duplicationQps = o.dbl("duplicationQps", d.duplicationQps),
                duplicationBurst = o.int("duplicationBurst", d.duplicationBurst),
                queryTimeoutMs = o.int("queryTimeoutMs", d.queryTimeoutMs),
                backoffBaseMs = o.long("backoffBaseMs", d.backoffBaseMs),
                backoffMaxMs = o.long("backoffMaxMs", d.backoffMaxMs),
                backoffJitter = o.dbl("backoffJitter", d.backoffJitter),
                timeoutThreshold = o.int("timeoutThreshold", d.timeoutThreshold),
                failureThreshold = o.int("failureThreshold", d.failureThreshold),
                ewmaAlpha = o.dbl("ewmaAlpha", d.ewmaAlpha),
                hysteresis = o.dbl("hysteresis", d.hysteresis),
                initialRttMs = o.dbl("initialRttMs", d.initialRttMs),
                transportWorkers = o.int("transportWorkers", d.transportWorkers),
                tcpNoDelay = o.bool("tcpNoDelay", d.tcpNoDelay),
                kcpLowLatency = o.bool("kcpLowLatency", d.kcpLowLatency),
                sendBufferBytes = o.int("sendBufferBytes", d.sendBufferBytes),
                recvBufferBytes = o.int("recvBufferBytes", d.recvBufferBytes),
                muxEnabled = o.bool("muxEnabled", d.muxEnabled),
                smuxStreamBufferKb = o.int("smuxStreamBufferKb", d.smuxStreamBufferKb),
                kcpWindowSize = o.int("kcpWindowSize", d.kcpWindowSize),
                tcpConcurrency = o.int("tcpConcurrency", d.tcpConcurrency),
                udpConcurrency = o.int("udpConcurrency", d.udpConcurrency),
                rejectQuic = o.bool("rejectQuic", d.rejectQuic),
            )
        }
    }
}

fun strategyLabel(strategy: String): String = when (strategy) {
    "auto" -> "Auto"
    "lowest_latency" -> "Lowest latency"
    "weighted" -> "Weighted"
    "round_robin" -> "Round-robin"
    else -> strategy
}

data class ResolverConfig(
    val id: String = "",
    val addr: String = "",
    val domainSuffix: String = "",
    val weight: Double = 1.0,
) {
    fun toJson(includeId: Boolean = true): JSONObject = JSONObject().apply {
        if (includeId && id.isNotBlank()) put("id", id)
        put("addr", addr)
        if (domainSuffix.isNotBlank()) put("domainSuffix", domainSuffix)
        put("weight", weight)
    }

    companion object {
        fun fromJson(o: JSONObject): ResolverConfig = ResolverConfig(
            id = o.str("id"),
            addr = o.str("addr"),
            domainSuffix = o.str("domainSuffix"),
            weight = o.dbl("weight", 1.0).let { if (it <= 0.0) 1.0 else it },
        )
    }
}

data class ResolverState(
    val id: String = "",
    val addr: String = "",
    val domainSuffix: String = "",
    val state: String = "idle",
    val ewmaRttMs: Double = 0.0,
    val lastRttMs: Double = 0.0,
    val capacityQps: Double = 0.0,
    val weight: Double = 1.0,
    val score: Double = 0.0,
    val successes: Long = 0L,
    val failures: Long = 0L,
    val timeouts: Long = 0L,
    val refused: Long = 0L,
    val servfail: Long = 0L,
    val timeoutStreak: Int = 0,
    val failStreak: Int = 0,
    val inFlight: Int = 0,
    val quarantineUntilMs: Long = 0L,
    val cooldownRemainingMs: Long = 0L,
    val lastError: String = "",
    val lastUsedMs: Long = 0L,
) {
    fun toConfig(): ResolverConfig = ResolverConfig(
        id = id,
        addr = addr,
        domainSuffix = domainSuffix,
        weight = if (weight > 0.0) weight else 1.0,
    )

    fun toSnapshotJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("addr", addr)
        if (domainSuffix.isNotBlank()) put("domainSuffix", domainSuffix)
        put("state", state)
        put("ewmaRttMs", ewmaRttMs)
        put("lastRttMs", lastRttMs)
        put("capacityQps", capacityQps)
        put("weight", weight)
        put("score", score)
        put("successes", successes)
        put("failures", failures)
        put("timeouts", timeouts)
        put("refused", refused)
        put("servfail", servfail)
        put("timeoutStreak", timeoutStreak)
        put("failStreak", failStreak)
        put("inFlight", inFlight)
        put("quarantineUntilMs", quarantineUntilMs)
        put("cooldownRemainingMs", cooldownRemainingMs)
        if (lastError.isNotBlank()) put("lastError", lastError)
        put("lastUsedMs", lastUsedMs)
    }

    companion object {
        fun fromJson(o: JSONObject): ResolverState = ResolverState(
            id = o.str("id"),
            addr = o.str("addr"),
            domainSuffix = o.str("domainSuffix"),
            state = o.str("state", "healthy"),
            ewmaRttMs = o.dbl("ewmaRttMs"),
            lastRttMs = o.dbl("lastRttMs"),
            capacityQps = o.dbl("capacityQps"),
            weight = o.dbl("weight", 1.0),
            score = o.dbl("score"),
            successes = o.long("successes"),
            failures = o.long("failures"),
            timeouts = o.long("timeouts"),
            refused = o.long("refused"),
            servfail = o.long("servfail"),
            timeoutStreak = o.int("timeoutStreak"),
            failStreak = o.int("failStreak"),
            inFlight = o.int("inFlight"),
            quarantineUntilMs = o.long("quarantineUntilMs"),
            cooldownRemainingMs = o.long("cooldownRemainingMs"),
            lastError = o.str("lastError"),
            lastUsedMs = o.long("lastUsedMs"),
        )
    }
}

data class PoolSnapshot(
    val settings: PoolSettings = PoolSettings(),
    val resolvers: List<ResolverState> = emptyList(),
    val updatedMs: Long = 0L,
) {
    fun toExportJson(): JSONObject = JSONObject().apply {
        put("version", 1)
        put("exportedAtMs", System.currentTimeMillis())
        put("settings", settings.toJson())
        put("resolvers", JSONArray().apply { resolvers.forEach { put(it.toSnapshotJson()) } })
    }

    companion object {
        fun fromJson(o: JSONObject): PoolSnapshot = PoolSnapshot(
            settings = o.obj("settings")?.let { PoolSettings.fromJson(it) } ?: PoolSettings(),
            resolvers = o.arr("resolvers").objectList().map { ResolverState.fromJson(it) },
            updatedMs = o.long("updatedMs"),
        )
    }
}

// ---------------------------------------------------------------------------
// Clone configuration and status
// ---------------------------------------------------------------------------

data class SshConfig(
    val addr: String = "",
    val user: String = "",
    val password: String = "",
    val privateKey: String = "",
    val hostKeySha256: String = "",
    val hostKeyAuthorizedKey: String = "",
    val allowInsecureHostKey: Boolean = false,
    val timeoutMs: Int = 15000,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("addr", addr)
        put("user", user)
        if (password.isNotEmpty()) put("password", password)
        if (privateKey.isNotBlank()) put("privateKey", privateKey)
        if (hostKeySha256.isNotBlank()) put("hostKeySha256", hostKeySha256)
        if (hostKeyAuthorizedKey.isNotBlank()) put("hostKeyAuthorizedKey", hostKeyAuthorizedKey)
        if (allowInsecureHostKey) put("allowInsecureHostKey", true)
        put("timeoutMs", timeoutMs)
    }

    companion object {
        fun fromJson(o: JSONObject?): SshConfig {
            if (o == null) return SshConfig()
            return SshConfig(
                addr = o.str("addr"),
                user = o.str("user"),
                password = o.str("password"),
                privateKey = o.str("privateKey"),
                hostKeySha256 = o.str("hostKeySha256"),
                hostKeyAuthorizedKey = o.str("hostKeyAuthorizedKey"),
                allowInsecureHostKey = o.bool("allowInsecureHostKey"),
                timeoutMs = o.int("timeoutMs", 15000).let { if (it <= 0) 15000 else it },
            )
        }
    }
}

data class UdpgwConfig(
    val host: String = "127.0.0.1",
    val port: Int = 7300,
    val disableDomainResolve: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("host", host)
        put("port", port)
        if (disableDomainResolve) put("disableDomainResolve", true)
    }

    companion object {
        fun fromJson(o: JSONObject?): UdpgwConfig {
            if (o == null) return UdpgwConfig()
            return UdpgwConfig(
                host = o.str("host", "127.0.0.1").ifBlank { "127.0.0.1" },
                port = o.int("port", 7300).let { if (it <= 0) 7300 else it },
                disableDomainResolve = o.bool("disableDomainResolve"),
            )
        }
    }
}

data class CloneConfig(
    val id: String = "",
    val name: String = "",
    val domain: String = "",
    val publicKey: String = "",
    val ssh: SshConfig = SshConfig(),
    val udpgw: UdpgwConfig = UdpgwConfig(),
    /** Local provenance label used by profile merging; never sent to the core. */
    val source: String = "",
) {
    val displayName: String get() = name.ifBlank { id.ifBlank { "Unnamed clone" } }

    fun toJson(): JSONObject = JSONObject().apply {
        if (id.isNotBlank()) put("id", id)
        if (name.isNotBlank()) put("name", name)
        put("domain", domain)
        put("publicKey", publicKey)
        put("ssh", ssh.toJson())
        put("udpgw", udpgw.toJson())
    }

    companion object {
        fun fromJson(o: JSONObject): CloneConfig = CloneConfig(
            id = o.str("id"),
            name = o.str("name"),
            domain = o.str("domain"),
            publicKey = o.str("publicKey"),
            ssh = SshConfig.fromJson(o.obj("ssh")),
            udpgw = UdpgwConfig.fromJson(o.obj("udpgw")),
            source = o.str("source"),
        )
    }
}

data class CloneStatus(
    val id: String = "",
    val name: String = "",
    val state: String = "stopped",
    val lastError: String = "",
    val socksAddr: String = "",
    val domain: String = "",
    val sshAddr: String = "",
    val tunnelMtu: Int = 0,
    val connectedSinceMs: Long = 0L,
    val reconnects: Long = 0L,
    val lastResolver: String = "",
    val txBytes: Long = 0L,
    val rxBytes: Long = 0L,
    val activeStreams: Long = 0L,
) {
    companion object {
        fun fromJson(o: JSONObject): CloneStatus = CloneStatus(
            id = o.str("id"),
            name = o.str("name").ifBlank { o.str("id") },
            state = o.str("state", "stopped"),
            lastError = o.str("lastError"),
            socksAddr = o.str("socksAddr"),
            domain = o.str("domain"),
            sshAddr = o.str("sshAddr"),
            tunnelMtu = o.int("tunnelMtu"),
            connectedSinceMs = o.long("connectedSinceMs"),
            reconnects = o.long("reconnects"),
            lastResolver = o.str("lastResolver"),
            txBytes = o.long("txBytes"),
            rxBytes = o.long("rxBytes"),
            activeStreams = o.long("activeStreams"),
        )
    }
}

// ---------------------------------------------------------------------------
// Balancer and telemetry
// ---------------------------------------------------------------------------

fun balancerStrategyLabel(strategy: String): String = when (strategy) {
    "auto" -> "Auto (latency score)"
    "lowest_latency" -> "Lowest latency"
    "round_robin" -> "Round-robin"
    "least_connections" -> "Least connections"
    "random" -> "Random"
    else -> strategy
}

data class BalancerConfig(
    val strategy: String = "auto",
    val listenAddr: String = "127.0.0.1:0",
    val hedgeDelayMs: Int = 250,
    val stallTimeoutMs: Int = 35000,
    val maxAttempts: Int = 3,
    val cooldownBaseMs: Int = 5000,
    val cooldownMaxMs: Int = 60000,
    val dialTimeoutMs: Int = 8000,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("strategy", strategy)
        put("listenAddr", listenAddr.ifBlank { "127.0.0.1:0" })
        put("hedgeDelayMs", hedgeDelayMs)
        put("stallTimeoutMs", stallTimeoutMs)
        put("maxAttempts", maxAttempts)
        put("cooldownBaseMs", cooldownBaseMs)
        put("cooldownMaxMs", cooldownMaxMs)
        put("dialTimeoutMs", dialTimeoutMs)
    }

    companion object {
        val STRATEGIES = listOf("auto", "lowest_latency", "round_robin", "least_connections", "random")

        fun fromJson(o: JSONObject?): BalancerConfig {
            val d = BalancerConfig()
            if (o == null) return d
            return BalancerConfig(
                strategy = o.str("strategy", d.strategy).let { if (it in STRATEGIES) it else d.strategy },
                listenAddr = o.str("listenAddr", d.listenAddr).ifBlank { d.listenAddr },
                hedgeDelayMs = o.int("hedgeDelayMs", d.hedgeDelayMs),
                stallTimeoutMs = o.int("stallTimeoutMs", d.stallTimeoutMs),
                maxAttempts = o.int("maxAttempts", d.maxAttempts),
                cooldownBaseMs = o.int("cooldownBaseMs", d.cooldownBaseMs),
                cooldownMaxMs = o.int("cooldownMaxMs", d.cooldownMaxMs),
                dialTimeoutMs = o.int("dialTimeoutMs", d.dialTimeoutMs),
            )
        }
    }
}

data class UpstreamStat(
    val id: String = "",
    val addr: String = "",
    val ewmaHandshakeMs: Double = 0.0,
    val successes: Long = 0L,
    val failures: Long = 0L,
    val failStreak: Int = 0,
    val cooldownRemainingMs: Long = 0L,
    val activeRelays: Int = 0,
    val score: Double = 0.0,
) {
    companion object {
        fun fromJson(o: JSONObject): UpstreamStat = UpstreamStat(
            id = o.str("id"),
            addr = o.str("addr"),
            ewmaHandshakeMs = o.dbl("ewmaHandshakeMs"),
            successes = o.long("successes"),
            failures = o.long("failures"),
            failStreak = o.int("failStreak"),
            cooldownRemainingMs = o.long("cooldownRemainingMs"),
            activeRelays = o.int("activeRelays"),
            score = o.dbl("score"),
        )
    }
}

data class BalancerStats(
    val listenAddr: String = "",
    val txBytes: Long = 0L,
    val rxBytes: Long = 0L,
    val activeRelays: Long = 0L,
    val upstreams: List<UpstreamStat> = emptyList(),
    val updatedMs: Long = 0L,
) {
    companion object {
        fun fromJson(o: JSONObject?): BalancerStats {
            if (o == null) return BalancerStats()
            return BalancerStats(
                listenAddr = o.str("listenAddr"),
                txBytes = o.long("txBytes"),
                rxBytes = o.long("rxBytes"),
                activeRelays = o.long("activeRelays"),
                upstreams = o.arr("upstreams").objectList().map { UpstreamStat.fromJson(it) },
                updatedMs = o.long("updatedMs"),
            )
        }
    }
}

data class AggregateTraffic(
    val txBytes: Long = 0L,
    val rxBytes: Long = 0L,
    val activeRelays: Long = 0L,
)

data class LogInfo(
    val count: Int = 0,
    val dropped: Long = 0L,
    val oldestSeq: Long = 0L,
    val newestSeq: Long = 0L,
)

data class Telemetry(
    val running: Boolean = false,
    val startedAtMs: Long = 0L,
    val uptimeMs: Long = 0L,
    val listenAddr: String = "",
    val socksPort: Int = 0,
    val pool: PoolSnapshot = PoolSnapshot(),
    val clones: List<CloneStatus> = emptyList(),
    val balancer: BalancerStats = BalancerStats(),
    val aggregate: AggregateTraffic = AggregateTraffic(),
    val logs: LogInfo = LogInfo(),
) {
    companion object {
        fun fromJson(json: String): Telemetry {
            val o = JSONObject(json)
            val agg = o.obj("aggregate")
            val logs = o.obj("logs")
            return Telemetry(
                running = o.bool("running"),
                startedAtMs = o.long("startedAtMs"),
                uptimeMs = o.long("uptimeMs"),
                listenAddr = o.str("listenAddr"),
                socksPort = o.int("socksPort"),
                pool = o.obj("pool")?.let { PoolSnapshot.fromJson(it) } ?: PoolSnapshot(),
                clones = o.arr("clones").objectList().map { CloneStatus.fromJson(it) },
                balancer = BalancerStats.fromJson(o.obj("balancer")),
                aggregate = AggregateTraffic(
                    txBytes = agg?.long("txBytes") ?: 0L,
                    rxBytes = agg?.long("rxBytes") ?: 0L,
                    activeRelays = agg?.long("activeRelays") ?: 0L,
                ),
                logs = LogInfo(
                    count = logs?.int("count") ?: 0,
                    dropped = logs?.long("dropped") ?: 0L,
                    oldestSeq = logs?.long("oldestSeq") ?: 0L,
                    newestSeq = logs?.long("newestSeq") ?: 0L,
                ),
            )
        }
    }
}

data class LogEntry(
    val seq: Long = 0L,
    val timeMs: Long = 0L,
    val level: String = "info",
    val source: String = "",
    val cloneId: String = "",
    val message: String = "",
) {
    companion object {
        fun fromJson(o: JSONObject): LogEntry = LogEntry(
            seq = o.long("seq"),
            timeMs = o.long("timeMs"),
            level = o.str("level", "info"),
            source = o.str("source"),
            cloneId = o.str("cloneId"),
            message = o.str("message"),
        )
    }
}

data class LogsResult(
    val entries: List<LogEntry> = emptyList(),
    val nextCursor: Long = 0L,
    val oldestSeq: Long = 0L,
    val newestSeq: Long = 0L,
    val dropped: Long = 0L,
    val returned: Int = 0,
    val truncated: Boolean = false,
) {
    companion object {
        fun fromJson(json: String): LogsResult {
            val o = JSONObject(json)
            return LogsResult(
                entries = o.arr("entries").objectList().map { LogEntry.fromJson(it) },
                nextCursor = o.long("nextCursor"),
                oldestSeq = o.long("oldestSeq"),
                newestSeq = o.long("newestSeq"),
                dropped = o.long("dropped"),
                returned = o.int("returned"),
                truncated = o.bool("truncated"),
            )
        }
    }
}
