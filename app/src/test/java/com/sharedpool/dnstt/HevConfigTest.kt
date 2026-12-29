package com.sharedpool.dnstt

import com.sharedpool.dnstt.core.CloneConfig
import com.sharedpool.dnstt.core.ResolverConfig
import com.sharedpool.dnstt.core.SshConfig
import com.sharedpool.dnstt.data.Profile
import com.sharedpool.dnstt.data.TunSettings
import com.sharedpool.dnstt.vpn.HevConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HevConfigTest {
    private val clone = CloneConfig(
        id = "clone-1",
        name = "One",
        domain = "t.example.com",
        publicKey = "11".repeat(32),
        ssh = SshConfig(addr = "127.0.0.1:22", user = "tunnel", password = "pw"),
    )

    private fun validProfile() = Profile(
        id = "p",
        name = "P",
        resolvers = listOf(ResolverConfig(id = "r1", addr = "1.1.1.1:53")),
        clones = listOf(clone),
    )

    @Test
    fun validProfilePassesValidation() {
        assertNull(HevConfig.validate(validProfile()))
    }

    @Test
    fun missingCloneOrResolverRejected() {
        assertNotNull(HevConfig.validate(validProfile().copy(clones = emptyList())))
        assertNotNull(HevConfig.validate(validProfile().copy(resolvers = emptyList())))
    }

    @Test
    fun tunSubnetMustMatchGatewayPlusOne() {
        val base = validProfile()
        assertNull(HevConfig.validateTun(base.tun))
        // Different third octet
        assertNotNull(HevConfig.validateTun(base.tun.copy(dnsAddress = "198.18.1.2")))
        // DNS must be gateway + 1
        assertNotNull(HevConfig.validateTun(base.tun.copy(dnsAddress = "198.18.0.3")))
        // Not a /30 gateway position
        assertNotNull(HevConfig.validateTun(base.tun.copy(ipv4Address = "198.18.0.2", dnsAddress = "198.18.0.3")))
        assertNotNull(HevConfig.validateTun(base.tun.copy(ipv4Address = "198.18.0.1", dnsAddress = "198.18.0.256")))
    }

    @Test
    fun mtuBoundsEnforced() {
        val tun = TunSettings()
        assertNull(HevConfig.validateTun(tun.copy(mtu = 1280)))
        assertNull(HevConfig.validateTun(tun.copy(mtu = 1500)))
        assertNotNull(HevConfig.validateTun(tun.copy(mtu = 1279)))
        assertNotNull(HevConfig.validateTun(tun.copy(mtu = 1501)))
    }

    @Test
    fun allowSplitTunnelRequiresAtLeastOneApp() {
        val tun = TunSettings(splitTunnelMode = TunSettings.SPLIT_ALLOW, splitPackages = emptyList())
        assertNotNull(HevConfig.validateTun(tun))
        assertNull(HevConfig.validateTun(tun.copy(splitPackages = listOf("com.example.app"))))
        // Disallow with an empty list behaves like off and is allowed.
        assertNull(HevConfig.validateTun(tun.copy(splitTunnelMode = TunSettings.SPLIT_DISALLOW)))
    }

    @Test
    fun ipv6ValidationWhenLeakProtectionEnabled() {
        val tun = TunSettings()
        assertNotNull(HevConfig.validateTun(tun.copy(ipv6Address = "not-an-ip")))
        assertNotNull(HevConfig.validateTun(tun.copy(ipv6Address = "fc00::1::2")))
        assertNotNull(HevConfig.validateTun(tun.copy(ipv6Address = "::")))
        // Disabled leak protection does not care about the IPv6 value.
        assertNull(HevConfig.validateTun(tun.copy(ipv6LeakProtection = false, ipv6Address = "garbage")))
    }

    @Test
    fun yamlContainsExpectedHevSections() {
        val yaml = HevConfig.buildYaml(validProfile(), 41234)
        assertTrue(yaml.contains("tunnel:"))
        assertTrue(yaml.contains("  mtu: 1400"))
        assertTrue(yaml.contains("  ipv4: '198.18.0.1'"))
        assertTrue(yaml.contains("  ipv6: 'fc00::1'"))
        assertTrue(yaml.contains("socks5:"))
        assertTrue(yaml.contains("  port: 41234"))
        assertTrue(yaml.contains("  address: '127.0.0.1'"))
        assertTrue(yaml.contains("  udp: 'tcp'"))
        assertTrue(yaml.contains("mapdns:"))
        assertTrue(yaml.contains("  address: '198.18.0.2'"))
        assertTrue(yaml.contains("  network: '100.64.0.0'"))
        assertTrue(yaml.contains("  netmask: '255.192.0.0'"))
        assertTrue(yaml.contains("  ipv6:"))
    }

    @Test
    fun yamlOmitsIpv6WhenLeakProtectionDisabled() {
        val profile = validProfile().copy(tun = TunSettings(ipv6LeakProtection = false))
        val yaml = HevConfig.buildYaml(profile, 1080)
        assertFalse(yaml.contains("  ipv6:"))
        assertTrue(yaml.contains("  port: 1080"))
    }
}
