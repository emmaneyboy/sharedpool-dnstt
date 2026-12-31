package com.sharedpool.dnstt.data

import com.sharedpool.dnstt.core.BalancerConfig
import com.sharedpool.dnstt.core.CloneConfig
import com.sharedpool.dnstt.core.PoolSettings
import com.sharedpool.dnstt.core.ResolverConfig
import com.sharedpool.dnstt.core.arr
import com.sharedpool.dnstt.core.bool
import com.sharedpool.dnstt.core.int
import com.sharedpool.dnstt.core.long
import com.sharedpool.dnstt.core.obj
import com.sharedpool.dnstt.core.objectList
import com.sharedpool.dnstt.core.str
import com.sharedpool.dnstt.core.stringList
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

/**
 * TUN / HEV / split-tunnel parameters. These are applied by VpnService when a
 * profile is connected; the UDPGW fields are merely defaults offered when a
 * new clone is created.
 */
data class TunSettings(
    val mtu: Int = 1400,
    val ipv4Address: String = "198.18.0.1",
    val ipv6Address: String = "fc00::1",
    val dnsAddress: String = "198.18.0.2",
    val dnsMode: String = DNS_MODE_HEV,
    val dnsServer1: String = DEFAULT_DNS_1,
    val dnsServer2: String = DEFAULT_DNS_2,
    val mapdnsNetwork: String = "100.64.0.0",
    val mapdnsNetmask: String = "255.192.0.0",
    val ipv6LeakProtection: Boolean = true,
    val splitTunnelMode: String = SPLIT_OFF,
    val splitPackages: List<String> = emptyList(),
    val udpgwHost: String = "127.0.0.1",
    val udpgwPort: Int = 7300,
) {
    /** True when HEV mapdns handles DNS instead of plain DNS servers. */
    val usesHevMapdns: Boolean get() = dnsMode != DNS_MODE_STANDARD

    /** DNS servers handed to Android's VpnService.Builder, in order. */
    fun dnsServers(): List<String> = if (usesHevMapdns) {
        listOf(dnsAddress.trim())
    } else {
        listOf(dnsServer1.trim(), dnsServer2.trim()).filter { it.isNotEmpty() }.distinct()
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("mtu", mtu)
        put("ipv4Address", ipv4Address)
        put("ipv6Address", ipv6Address)
        put("dnsAddress", dnsAddress)
        put("dnsMode", dnsMode)
        put("dnsServer1", dnsServer1)
        put("dnsServer2", dnsServer2)
        put("mapdnsNetwork", mapdnsNetwork)
        put("mapdnsNetmask", mapdnsNetmask)
        put("ipv6LeakProtection", ipv6LeakProtection)
        put("splitTunnelMode", splitTunnelMode)
        put("splitPackages", JSONArray().apply { splitPackages.forEach { put(it) } })
        put("udpgwHost", udpgwHost)
        put("udpgwPort", udpgwPort)
    }

    companion object {
        const val SPLIT_OFF = "off"
        const val SPLIT_ALLOW = "allow"
        const val SPLIT_DISALLOW = "disallow"

        const val DNS_MODE_HEV = "hev"
        const val DNS_MODE_STANDARD = "standard"
        const val DEFAULT_DNS_1 = "8.8.8.8"
        const val DEFAULT_DNS_2 = "8.8.4.4"

        fun splitModeLabel(mode: String): String = when (mode) {
            SPLIT_ALLOW -> "Only selected apps use the VPN"
            SPLIT_DISALLOW -> "Selected apps bypass the VPN"
            else -> "All apps use the VPN"
        }

        fun fromJson(o: JSONObject?): TunSettings {
            val d = TunSettings()
            if (o == null) return d
            return TunSettings(
                mtu = o.int("mtu", d.mtu),
                ipv4Address = o.str("ipv4Address", d.ipv4Address),
                ipv6Address = o.str("ipv6Address", d.ipv6Address),
                dnsAddress = o.str("dnsAddress", d.dnsAddress),
                dnsMode = if (o.str("dnsMode", d.dnsMode) == DNS_MODE_STANDARD) DNS_MODE_STANDARD else DNS_MODE_HEV,
                dnsServer1 = o.str("dnsServer1", d.dnsServer1),
                dnsServer2 = o.str("dnsServer2", d.dnsServer2),
                mapdnsNetwork = o.str("mapdnsNetwork", d.mapdnsNetwork),
                mapdnsNetmask = o.str("mapdnsNetmask", d.mapdnsNetmask),
                ipv6LeakProtection = o.bool("ipv6LeakProtection", d.ipv6LeakProtection),
                splitTunnelMode = o.str("splitTunnelMode", d.splitTunnelMode),
                splitPackages = o.arr("splitPackages").stringList(),
                udpgwHost = o.str("udpgwHost", d.udpgwHost),
                udpgwPort = o.int("udpgwPort", d.udpgwPort),
            )
        }
    }
}

data class Profile(
    val id: String = "",
    val name: String = "",
    val pool: PoolSettings = PoolSettings(),
    val resolvers: List<ResolverConfig> = emptyList(),
    val clones: List<CloneConfig> = emptyList(),
    val balancer: BalancerConfig = BalancerConfig(),
    val tun: TunSettings = TunSettings(),
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("pool", pool.toJson())
        put("resolvers", JSONArray().apply { resolvers.forEach { put(it.toJson()) } })
        put("clones", JSONArray().apply {
            clones.forEach { c ->
                // `source` is an app-side merge provenance label. CloneConfig.toJson
                // deliberately omits it from engine payloads; persistence adds it.
                put(c.toJson().put("source", c.source))
            }
        })
        put("balancer", balancer.toJson())
        put("tun", tun.toJson())
        put("createdAtMs", createdAtMs)
        put("updatedAtMs", updatedAtMs)
    }

    companion object {
        fun fromJson(o: JSONObject): Profile = Profile(
            id = o.str("id"),
            name = o.str("name"),
            pool = o.obj("pool")?.let { PoolSettings.fromJson(it) } ?: PoolSettings(),
            resolvers = o.arr("resolvers").objectList().map { ResolverConfig.fromJson(it) },
            clones = o.arr("clones").objectList().map { CloneConfig.fromJson(it) },
            balancer = BalancerConfig.fromJson(o.obj("balancer")),
            tun = TunSettings.fromJson(o.obj("tun")),
            createdAtMs = o.long("createdAtMs"),
            updatedAtMs = o.long("updatedAtMs"),
        )
    }
}

/** Builders shared by the store, merge dialog, and UI tests. */
object ProfileIds {
    private val rng = SecureRandom()

    fun randomHex(bytes: Int): String {
        val buf = ByteArray(bytes)
        rng.nextBytes(buf)
        return buf.joinToString("") { "%02x".format(it) }
    }

    fun newProfileId(): String = "profile-${randomHex(4)}"

    fun newCloneId(existing: Set<String>, base: String = "clone"): String {
        var candidate = sanitizeCloneBase(base)
        repeat(8) {
            val id = "$candidate-${randomHex(3)}"
            if (id !in existing) return id
        }
        return "$candidate-${randomHex(6)}"
    }

    fun newResolverId(existing: Set<String>): String {
        repeat(8) {
            val id = "resolver-${randomHex(3)}"
            if (id !in existing) return id
        }
        return "resolver-${randomHex(6)}"
    }

    fun sanitizeCloneBase(raw: String): String {
        val cleaned = raw.lowercase()
            .map { ch -> if (ch.isLetterOrDigit() && ch.code < 128 || ch == '-' || ch == '_' || ch == '.') ch else '-' }
            .joinToString("")
            .trim('-', '.', '_')
            .take(40)
        return if (cleaned.isBlank()) "clone" else cleaned
    }
}

/**
 * Merges a source profile into a target profile. Each clone of the source can
 * be copied a chosen number of times (per-source clone counts); zero skips it.
 * Resolvers dedupe by endpoint and domain suffix. Target routing settings are
 * preserved.
 */
object ProfileMerge {
    fun merge(
        target: Profile,
        source: Profile,
        cloneCounts: Map<String, Int>,
        nowMs: Long = System.currentTimeMillis(),
    ): Profile {
        val existingCloneIds = target.clones.map { it.id }.toMutableSet()
        val newClones = target.clones.toMutableList()
        source.clones.forEach { src ->
            val count = (cloneCounts[src.id] ?: 0).coerceIn(0, 12)
            for (copy in 1..count) {
                val base = if (src.id.isNotBlank()) src.id else "clone"
                val id = ProfileIds.newCloneId(existingCloneIds, base)
                existingCloneIds.add(id)
                val copyName = if (count > 1 || target.clones.any { it.name == src.displayName }) {
                    "${src.displayName} ($copy)".take(80)
                } else {
                    src.displayName.take(80)
                }
                newClones.add(
                    src.copy(
                        id = id,
                        name = copyName,
                        source = source.name.ifBlank { source.id },
                    )
                )
            }
        }

        val existingResolverIds = target.resolvers.map { it.id }.filter { it.isNotBlank() }.toMutableSet()
        val seenEndpoints = target.resolvers.map { resolverKey(it) }.toMutableSet()
        val newResolvers = target.resolvers.toMutableList()
        source.resolvers.forEach { src ->
            val key = resolverKey(src)
            if (key in seenEndpoints) return@forEach
            var id = src.id
            if (id.isBlank() || id in existingResolverIds) {
                id = ProfileIds.newResolverId(existingResolverIds)
            }
            existingResolverIds.add(id)
            seenEndpoints.add(key)
            newResolvers.add(src.copy(id = id))
        }

        return target.copy(
            resolvers = newResolvers,
            clones = newClones,
            updatedAtMs = nowMs,
        )
    }

    fun resolverKey(r: ResolverConfig): String =
        "${r.addr.trim().lowercase()}|${r.domainSuffix.trim().lowercase().trimEnd('.')}"
}
