# Tunnel notes: KCP + Noise jitter, mobile MTU, HEV mapdns and leak protection

## KCP + Noise over DNS: jitter trade-offs

- Each clone runs the dnstt-compatible stack: `wire.DNSPacketConn` → KCP (`SetStreamMode(true)`, `SetNoDelay(0,0,0,1)`, window `QueueSize/2 = 64`) → Noise NK → smux v2 (`MaxStreamBuffer = 1 MiB`, idle timeout 2 min) → SSH.
- KCP's congestion window is disabled (`nc=1`) exactly like upstream dnstt-client. Flow control comes from the DNS tunnel's own polling discipline (DNSPacketConn emits empty poll queries whose rate adapts between 500 ms and 10 s, plus one poll credit per received data payload). This avoids KCP backing off spuriously when DNS round trips are highly variable.
- DNS jitter is large on mobile networks (LTE/5G handovers, carrier NAT, resolver anycast changes): RTTs observed by the shared pool typically range from 20 ms to 600 ms+ with occasional multi-second stalls. Consequences:
  - **No aggressive RTO tuning.** KCP retransmission timing is left at upstream dnstt values; too-short RTOs would cause duplicate retransmits that amplify DNS query volume and burn resolver goodwill (the "query storm" failure mode).
  - **Pool-level adaptation absorbs resolver jitter.** EWMA RTT with alpha 0.25 and Auto hysteresis 0.15 keep a stable resolver while it stays within 15 % of the best score, avoiding flapping between resolvers whose RTT difference is within normal jitter.
  - **Duplication is opt-in and rate-limited.** A second copy of a slow query can cut tail latency during stalls, but duplicates multiply resolver load; the per-resolver token bucket (default 2 qps, burst 4) bounds worst-case extra traffic. Duplication is skipped for half-open probes and never penalised when cancelled.
  - **Query timeout 3 s default.** Shorter timeouts classify jitter as failure and quarantine healthy resolvers; longer timeouts slow failover. Timeout quarantine requires `timeoutThreshold` (default 2) consecutive timeouts, while `REFUSED`/`SERVFAIL` (explicit resolver signals) quarantine immediately.
  - **Balancer hedging tolerates clone-level jitter.** The balancer waits `hedgeDelayMs` (default 250 ms) for the best clone's SOCKS handshake before racing the next clone; the first success wins. CONNECT relays are only killed by the stall watchdog when the client has sent bytes awaiting a reply and nothing moved in either direction for 35 s, so an idle keep-alive connection or slow-but-progressing download is not cut off.
- **Trade-off summary:** lower KCP RTO/higher windows improve throughput on stable links but increase duplicate DNS load under jitter; disabling nc would make KCP interpret DNS tail latency as congestion and collapse throughput. The chosen configuration mirrors dnstt-server expectations (interoperability) and pushes jitter resilience into the shared pool, duplication caps and balancer hedging.

## Mobile MTU behavior

- **Outer DNS payload (per-query capacity).** `dnsNameCapacity(domain)` computes how many bytes fit into the encoded DNS name (255-octet limit minus domain labels, base32 8→5 expansion, 63-char label packing). dnstt's tunnel MTU is `capacity − clientID(8) − paddingLen(1) − padding(3) − dataLen(1)`, matching upstream `dnstt-client`. Short domains leave more payload per query; the minimum accepted is 80 bytes. This `tunnelMtu` is reported per clone and shown in the UI.
- **KCP MTU.** Set from the same `tunnelMTU` (not the TUN MTU). KCP stream mode coalesces consecutive sends into segments up to this MTU.
- **TUN MTU (default 1400).** Android `VpnService.Builder.setMtu(1400)` and HEV `tunnel.mtu: 1400`. Rationale:
  - 1500 risks fragmentation/reassembly pressure on the outer network when combined with UDP/SSH/TCP headers on the path between resolver and dnstt server or when IPv6 is enabled (IPv6 minimum link MTU is 1280).
  - 1280 is the IPv6 minimum; 1400 leaves headroom for IPv6 encapsulation while keeping per-packet overhead of TCP, SSH, smux and Noise low.
  - Smaller MTU reduces per-query DNS fragmentation but increases packet count; 1400 is a good compromise. Validated range in settings: 1280–1500.
- **UDP payload sizes.** HEV's UDP-in-TCP frames carry a 16-bit payload length (up to 65535). badvpn udpgw frames carry a 16-bit PacketProto length; the Go codec caps single UDP payloads at 65000 bytes and rejects frames that cannot fit. HEV emits datagrams sized by lwIP/TUN MTU, well within these bounds.
- **16 KiB page-size devices (Android 15+).** HEV 2.21.0 links with `-Wl,-z,max-page-size=16384` and `APP_SUPPORT_FLEXIBLE_PAGE_SIZES=true`; the build script preserves both. The Go AAR and CMake bridge are built with NDK 28.2.13676358, which produces 16 KiB-compatible ELF alignments by default.
- **IPv6.** When `ipv6LeakProtection` is on (default), the TUN gets `fc00::1/64` and a `::/0` route, and HEV is given `tunnel.ipv6: 'fc00::1'`. This captures IPv6 traffic instead of letting it bypass the VPN. If a user turns it off, the UI shows a warning that IPv6 is not routed into the tunnel.

## HEV mapdns and domain-mapped UDP replies

- HEV's `mapdns` listens inside lwIP on the virtual DNS address (default `198.18.0.2:53`). It answers DNS queries from apps and rewrites A/AAAA answers to synthetic addresses in `100.64.0.0/10` (`mapdns.network` / `mapdns.netmask`), remembering the original domain for a session.
- For **TCP**, HEV sends the original domain name in the SOCKS5 CONNECT request; the SSH server resolves it (no local DNS leak).
- For **UDP**, HEV opens a CMD `0x05` UDP-in-TCP session and frames each datagram with a SOCKS5 destination address that can be `ATYP=domain` for a domain-mapped flow. badvpn udpgw only accepts **IP literals** (IPv4/IPv6 + port), so each clone resolves domain destinations through `pool.LookupIP` (via the shared resolver pool, EDNS0 A then AAAA fallback, NXDOMAIN counted as healthy) before calling `udpgw.Session.Send`. Results are cached 60 s, failures 10 s. Set `udpgw.disableDomainResolve` to reject domain destinations instead.
- **Why numeric reply addresses are sufficient:** when udpgw returns a datagram, the clone writes an HEV UDP-in-TCP frame whose destination address is the numeric source address from the udpgw packet (`socks5.AddrFromAddrPort`). HEV's receive path (`hev_socks5_udp_fwd_b`) does not match the frame address against a cached domain for domain-mapped flows: it remembers the originating lwIP UDP socket (`self->addr`/`self->port`) and injects every inbound datagram of that UDP session into it. For plain IP flows the numeric address is exactly what lwIP expects. Therefore replying with the resolved numeric address works for both flow types, and no synthetic `100.64.x.x` address ever leaves the device.

## Transport tuning options

- **KCP low-latency mode** (`pool.kcpLowLatency`, default off). Off mirrors dnstt-client: `SetNoDelay(0, 0, 0, 1)` (no delayed-send tuning, no fast resend, congestion window off). On uses `SetNoDelay(1, 10, 2, 1)`: immediate sends, 10 ms internal flush, fast resend after 2 skips, congestion window still off. Lower latency on stable links; can add duplicate DNS queries when RTT is jittery. Read when a clone (re)connects.
- **TCP_NODELAY** (`pool.tcpNoDelay`, default on). Applied with the socket buffers and keepalive in `internal/nettune` to the loopback TCP connections accepted by the balancer, dialled from the balancer to each clone, and accepted by the clone-local SOCKS5 listener. When off, `SetNoDelay(false)` is set explicitly (Go enables TCP_NODELAY by default).
- **Balancer strategy** (`balancer.strategy`, default `auto`). Methods: `auto` (EWMA handshake latency × failure penalty × active relays), `lowest_latency`, `round_robin`, `least_connections`, `random`. Every method keeps cooldown ordering and hedged failover; the method only sets the order in which candidate clones are tried.
- **Send/receive buffers** (`pool.sendBufferBytes`, `pool.recvBufferBytes`, default 262144 each, range 4096–8388608). Applied as `SO_SNDBUF`/`SO_RCVBUF` to the loopback TCP sockets accepted by the balancer, dialled by the balancer and accepted by each clone-local SOCKS listener. The balancer follows the pool values unless its own config sets different values. Resolver UDP sockets keep their 1 MiB buffers.
- **Mux switch** (`pool.muxEnabled`, default on). On: smux v2 multiplexes streams over one dnstt tunnel; `pool.smuxStreamBufferKb` (default 1024) sets the per-stream smux buffer. Off: the single SSH connection runs directly over Noise/KCP without smux framing. Read when a clone reconnects.
- **KCP window** (`pool.kcpWindowSize`, default 64 segments, range 8–256). Sets the KCP send/receive window (`SetWindowSize`). A larger window allows more data in flight on high-latency links; too large a window can overflow the DNS tunnel queues under heavy loss.
- **TCP/UDP concurrency** (`pool.tcpConcurrency`, `pool.udpConcurrency`, default 0 = unlimited, range 0–4096). Cap simultaneous clone-local TCP streams and UDP-in-TCP sessions per clone. New streams above the cap get a SOCKS general-failure reply, so one clone cannot be starved by another.
- **Reject QUIC** (`pool.rejectQuic`, default off). Drops UDP port 443 datagrams in the clone UDP-over-TCP bridge so browsers and apps fall back to TCP/HTTPS. Useful when QUIC performs badly over the UDP-over-TCP plus udpgw path.

## DNS modes: HEV mapdns or standard DNS

- **HEV mapdns (default).** Android is given only the virtual DNS address (`198.18.0.2`). HEV's mapdns answers inside lwIP and rewrites A/AAAA answers to synthetic `100.64.0.0/10` addresses. Clones resolve those names through the shared resolver pool before passing IP literals to udpgw.
- **Standard DNS.** HEV's `mapdns` section is left out of the YAML config. Android is given real DNS servers (default `8.8.8.8` and `8.8.4.4`, both editable; server 2 can be empty). The DNS packets are captured by the TUN and carried through HEV → local SOCKS5 balancer → clone → SSH → udpgw (UDP-over-TCP, CMD `0x05`). No synthetic addresses are used, and DNS still never leaves the device as raw UDP. udpgw must be reachable for this mode to work.
- The mode is per profile (`tun.dnsMode`: `hev` or `standard`) and is chosen in Settings → Connection & VPN → TUN, HEV & leak protection. It applies on the next connection.

## Strict DNS / IPv6 leak protection

- Android's VPN builder is given only the virtual DNS address (`198.18.0.2` by default) and a default IPv4 route; apps cannot reach a real DNS server outside the TUN except through the captured default route. HEV mapdns intercepts port-53 traffic addressed to the virtual DNS server and answers locally within the tunnel.
- IPv6 is captured with a TUN address and default IPv6 route by default so IPv6-capable apps cannot bypass the tunnel via native IPv6.
- UDP never leaves as raw UDP from the device: HEV is configured with `socks5.udp: 'tcp'`, so UDP becomes SOCKS5 CMD `0x05` streams over the local balancer and SSH tunnel (badvpn udpgw egresses UDP from the SSH server).
- The only sockets that intentionally bypass the VPN are the pool's resolver UDP sockets, marked with `VpnService.protect(fd)` through the gomobile `Protector` interface. They connect only to user-configured literal resolver IPs. The balancer listens on loopback only (`127.0.0.1`); the clone-local SOCKS5 listeners bind `127.0.0.1:0`.
- Split tunneling:
  - `off`: all apps use the VPN;
  - `allow`: only selected packages are allowed into the TUN (must select at least one);
  - `disallow`: selected packages bypass the TUN; this app's own package is always excluded from the disallow list so protected underlay sockets and loopback traffic keep working.
