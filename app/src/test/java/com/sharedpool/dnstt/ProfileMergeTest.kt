package com.sharedpool.dnstt

import com.sharedpool.dnstt.core.BalancerConfig
import com.sharedpool.dnstt.core.CloneConfig
import com.sharedpool.dnstt.core.PoolSettings
import com.sharedpool.dnstt.core.ResolverConfig
import com.sharedpool.dnstt.core.SshConfig
import com.sharedpool.dnstt.data.Profile
import com.sharedpool.dnstt.data.ProfileMerge
import com.sharedpool.dnstt.data.TunSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileMergeTest {
    private fun clone(id: String, name: String = "Clone $id") = CloneConfig(
        id = id,
        name = name,
        domain = "t.example.com",
        publicKey = "00".repeat(32),
        ssh = SshConfig(addr = "127.0.0.1:22", user = "tunnel", password = "secret"),
    )

    private fun resolver(id: String, addr: String, suffix: String = "") = ResolverConfig(
        id = id,
        addr = addr,
        domainSuffix = suffix,
        weight = 1.5,
    )

    @Test
    fun mergeCopiesPerSourceCountsWithUniqueIdsAndProvenance() {
        val target = Profile(
            id = "target",
            name = "Target",
            pool = PoolSettings(strategy = "weighted"),
            clones = listOf(clone("existing")),
            resolvers = listOf(resolver("r1", "1.1.1.1:53")),
        )
        val source = Profile(
            id = "source",
            name = "Source",
            pool = PoolSettings(strategy = "round_robin"),
            clones = listOf(clone("a", "Alpha"), clone("b", "Beta")),
            resolvers = listOf(
                resolver("s1", "9.9.9.9:53", ".example.com"),
                resolver("s2", "1.1.1.1:53"), // duplicate endpoint of target
                resolver("s3", "8.8.8.8:53"),
            ),
            balancer = BalancerConfig(hedgeDelayMs = 900),
            tun = TunSettings(mtu = 1300),
        )

        val merged = ProfileMerge.merge(
            target = target,
            source = source,
            cloneCounts = mapOf("a" to 3, "b" to 0),
            nowMs = 1234L,
        )

        // 1 existing + 3 copies of "a"; "b" skipped.
        assertEquals(4, merged.clones.size)
        val added = merged.clones.drop(1)
        assertEquals(3, added.size)
        assertTrue(added.all { it.domain == "t.example.com" && it.ssh.user == "tunnel" })
        assertTrue(added.all { it.source == "Source" })
        assertEquals(3, added.map { it.id }.toSet().size)
        assertTrue(added.none { it.name == "Beta" || it.name == "Alpha" })
        assertTrue(added.all { it.name.startsWith("Alpha (") })

        // Resolvers: r1 kept, s2 deduped against r1, s1 and s3 appended.
        assertEquals(listOf("1.1.1.1:53", "9.9.9.9:53", "8.8.8.8:53"), merged.resolvers.map { it.addr })
        assertEquals(3, merged.resolvers.map { it.id }.toSet().size)

        // Target policy and TUN/balancer settings are preserved.
        assertEquals("weighted", merged.pool.strategy)
        assertEquals(250, merged.balancer.hedgeDelayMs)
        assertEquals(1400, merged.tun.mtu)
        assertEquals(1234L, merged.updatedAtMs)
    }

    @Test
    fun mergeResolvesIdCollisionsAcrossProfiles() {
        val target = Profile(
            id = "t",
            name = "T",
            resolvers = listOf(resolver("r1", "1.1.1.1:53")),
        )
        val source = Profile(
            id = "s",
            name = "S",
            resolvers = listOf(resolver("r1", "9.9.9.9:53")),
        )
        val merged = ProfileMerge.merge(target, source, emptyMap())
        assertEquals(2, merged.resolvers.size)
        assertNotEquals(merged.resolvers[0].id, merged.resolvers[1].id)
        assertEquals("1.1.1.1:53", merged.resolvers[0].addr)
        assertEquals("9.9.9.9:53", merged.resolvers[1].addr)
    }

    @Test
    fun resolverKeyNormalizesEndpointAndSuffix() {
        val a = ResolverConfig(addr = " 1.1.1.1:53 ", domainSuffix = "Example.COM.")
        val b = ResolverConfig(addr = "1.1.1.1:53", domainSuffix = "example.com")
        assertEquals(ProfileMerge.resolverKey(a), ProfileMerge.resolverKey(b))
    }

    @Test
    fun cloneCountsAreClamped() {
        val source = Profile(id = "s", name = "S", clones = listOf(clone("x")))
        val merged = ProfileMerge.merge(Profile(id = "t", name = "T"), source, mapOf("x" to 99))
        assertEquals(12, merged.clones.size)
    }
}
