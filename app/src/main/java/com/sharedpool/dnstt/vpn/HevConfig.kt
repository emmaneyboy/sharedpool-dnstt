package com.sharedpool.dnstt.vpn

import com.sharedpool.dnstt.data.Profile
import com.sharedpool.dnstt.data.TunSettings

/**
 * Builds the hev-socks5-tunnel YAML configuration and validates TUN inputs
 * before they reach Android's VpnService.Builder.
 *
 * Strict leak protection:
 *  - Only the synthetic DNS address is handed to Android as a DNS server.
 *  - The default IPv4 route (and, by default, the default IPv6 route) are
 *    captured by the TUN, so no traffic can escape via the underlying network.
 *  - In the default "hev" DNS mode, HEV's mapdns intercepts DNS to the virtual
 *    DNS server and maps answers into 100.64.0.0/10, which the SOCKS5 layer
 *    later resolves through the shared resolver pool before contacting badvpn
 *    udpgw (IP literals only).
 *  - In "standard" DNS mode, HEV mapdns is not configured. Android is given
 *    real DNS servers (default 8.8.8.8 and 8.8.4.4) and those DNS packets are
 *    carried inside the same tunnel through SOCKS5 UDP-over-TCP to udpgw.
 *  - UDP is carried over TCP (SOCKS5 CMD 0x05) so it is never leaked as raw
 *    UDP outside the tunnel.
 */
object HevConfig {
    fun buildYaml(profile: Profile, socksPort: Int): String {
        val tun = profile.tun
        val sb = StringBuilder()
        sb.append("tunnel:\n")
        sb.append("  mtu: ").append(tun.mtu).append('\n')
        sb.append("  ipv4: ").append(q(tun.ipv4Address)).append('\n')
        if (tun.ipv6LeakProtection) {
            sb.append("  ipv6: ").append(q(tun.ipv6Address)).append('\n')
        }
        sb.append("  icmp: 'off'\n")
        sb.append("socks5:\n")
        sb.append("  port: ").append(socksPort).append('\n')
        sb.append("  address: '127.0.0.1'\n")
        sb.append("  udp: 'tcp'\n")
        if (tun.usesHevMapdns) {
            sb.append("mapdns:\n")
            sb.append("  address: ").append(q(tun.dnsAddress)).append('\n')
            sb.append("  port: 53\n")
            sb.append("  network: ").append(q(tun.mapdnsNetwork)).append('\n')
            sb.append("  netmask: ").append(q(tun.mapdnsNetmask)).append('\n')
            sb.append("  cache-size: 10000\n")
        }
        sb.append("misc:\n")
        sb.append("  task-stack-size: 86016\n")
        sb.append("  log-level: 'warn'\n")
        return sb.toString()
    }

    private fun q(value: String): String = "'" + value.replace("'", "''") + "'"

    /** Returns null when valid, otherwise a user-facing validation error. */
    fun validate(profile: Profile): String? {
        validateTun(profile.tun)?.let { return it }
        if (profile.clones.isEmpty()) return "Add at least one clone in Profiles & Clones before connecting."
        if (profile.resolvers.isEmpty()) return "Add at least one resolver in Pool Inspector before connecting."
        return null
    }

    /** Validates only the TUN / HEV / split-tunnel fields. */
    fun validateTun(tun: TunSettings): String? {
        if (tun.mtu !in 1280..1500) {
            return "TUN MTU must be between 1280 and 1500 (recommended: 1400)."
        }
        if (!isIpv4(tun.ipv4Address)) return "TUN IPv4 address must be a numeric IPv4 address."
        if (tun.dnsMode != TunSettings.DNS_MODE_HEV && tun.dnsMode != TunSettings.DNS_MODE_STANDARD) {
            return "Unknown DNS mode."
        }
        if (tun.usesHevMapdns) {
            if (!isIpv4(tun.dnsAddress)) return "Virtual DNS address must be a numeric IPv4 address."
            if (!sameSubnet30(tun.ipv4Address, tun.dnsAddress)) {
                return "Virtual DNS must sit in the same /30 TUN subnet as the IPv4 address (for example 198.18.0.1 and 198.18.0.2)."
            }
            if (!isIpv4(tun.mapdnsNetwork)) return "mapdns network must be a numeric IPv4 network base."
            if (!isIpv4(tun.mapdnsNetmask)) return "mapdns netmask must be a numeric IPv4 netmask."
        } else {
            if (!isIpv4(tun.dnsServer1)) return "DNS server 1 must be a numeric IPv4 address (for example 8.8.8.8)."
            if (tun.dnsServer2.isNotBlank() && !isIpv4(tun.dnsServer2)) {
                return "DNS server 2 must be a numeric IPv4 address (for example 8.8.4.4), or leave it empty."
            }
            if (tun.dnsServers().isEmpty()) return "Add at least one standard DNS server."
        }
        if (tun.ipv6LeakProtection) {
            if (!isIpv6Loose(tun.ipv6Address)) return "TUN IPv6 address must be a numeric IPv6 address."
        }
        if (tun.udpgwHost.isBlank() || tun.udpgwHost.any { it.isWhitespace() || it == '/' || it == '\\' }) {
            return "Default udpgw host is invalid."
        }
        if (tun.udpgwPort !in 1..65535) return "Default udpgw port must be in 1..65535."
        if (tun.splitTunnelMode !in setOf(
                TunSettings.SPLIT_OFF, TunSettings.SPLIT_ALLOW, TunSettings.SPLIT_DISALLOW
            )
        ) {
            return "Unknown split-tunnel mode."
        }
        if (tun.splitTunnelMode == TunSettings.SPLIT_ALLOW && tun.splitPackages.isEmpty()) {
            return "Select at least one app for an allow-only split tunnel, or turn split tunneling off."
        }
        return null
    }

    private fun isIpv4(value: String): Boolean {
        val parts = value.trim().split('.')
        if (parts.size != 4) return false
        return parts.all { p ->
            p.isNotEmpty() && p.length <= 3 && p.all { it.isDigit() } && (p.toIntOrNull() ?: -1) in 0..255
        }
    }

    private fun sameSubnet30(gateway: String, dns: String): Boolean {
        val g = gateway.split('.').mapNotNull { it.toIntOrNull() }
        val d = dns.split('.').mapNotNull { it.toIntOrNull() }
        if (g.size != 4 || d.size != 4) return false
        if (g[0] != d[0] || g[1] != d[1] || g[2] != d[2]) return false
        // A /30 has four addresses; .1 is the conventional gateway and .2 the
        // virtual DNS. Requiring this exact layout avoids unreachable DNS.
        return g[3] % 4 == 1 && d[3] == g[3] + 1 && g[3] in 1..253
    }

    private fun isIpv6Loose(value: String): Boolean {
        val v = value.trim()
        if (v.length !in 2..45) return false
        if (v.count { it == ':' } < 2) return false
        if (!v.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) return false
        if (v == "::" || v == "::1") return false
        // Reject more than one "::" compression marker.
        if (v.windowed(2).count { it == "::" } > 1) return false
        return true
    }
}
