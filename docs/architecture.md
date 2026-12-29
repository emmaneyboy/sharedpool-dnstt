# Architecture

```
┌──────────────────────────── Android app (Kotlin / Compose) ────────────────────────────┐
│ MainActivity ── VpnService.prepare consent ──▶ VpnController ──▶ DnsttVpnService       │
│   │                                                                  │ 1 Hz poller     │
│   ├─ Compose screens (Dashboard/Pool/Profiles/Logs/Settings)         ▼                  │
│   ├─ ProfileStore (SharedPreferences JSON, app-private)      RuntimeState (StateFlows) │
│   └─ EngineBridge ──(gomobile JNI)──▶ com.sharedpool.dnstt.mobile.Core                  │
└────────────────────────────────────────────────────────────────────────────────────────┘
        │ TUN fd + YAML                                   ▲ config JSON / telemetry JSON
        ▼                                                 │
┌─ hev-socks5-tunnel 2.21.0 ─┐              ┌──────────── Go core (gomobile AAR) ─────────┐
│ lwIP TCP/IP over TUN       │  SOCKS5 TCP  │ engine.Engine                               │
│ mapdns → synthetic 100.64/10│  CMD 0x01    │  ├─ balancer.Balancer (127.0.0.1:0)         │
│ UDP over TCP (CMD 0x05)    │─────────────▶│  ├─ clone.Manager ─▶ clone.Clone (1..n)     │
└────────────────────────────┘  + UDP-in-TCP│  │     ├─ wire.DNSPacketConn (libdnstt)     │
                                            │  │     ├─ kcp.UDPSession ─ Noise ─ smux v2  │
                                            │  │     ├─ SSH client (direct-tcpip)        │
                                            │  │     ├─ clone-local SOCKS5 upstream     │
                                            │  │     └─ udpgw.Session over SSH stream   │
                                            │  └─ pool.Pool (SHARED by all clones)       │
                                            │        ├─ routerTransport (6 workers)      │
                                            │        ├─ shared per-resolver UDP sockets  │
                                            │        └─ LookupIP for mapdns domains      │
                                            └────────────────────────────────────────────┘
```

## Request paths

### TCP

1. App socket enters the TUN; HEV's lwIP terminates TCP and asks its SOCKS5 client to `CONNECT`.
2. HEV opens a connection to the local balancer (`127.0.0.1:<socksPort>`) with CMD `0x01`.
3. The balancer ranks clone upstreams, dials the best one (hedging to the next after `hedgeDelayMs` on stall/error), forwards the request, normalizes the success reply to `0.0.0.0:0`, and relays bytes.
4. The clone's local SOCKS5 server opened an SSH `direct-tcpip` channel to the destination host (the SSH server resolves names; no local DNS lookup leaks) and relays with half-close propagation and byte counters.
5. The SSH connection itself runs over a smux stream on `Noise(KCP)` where every KCP datagram is a DNS query/response carried by the shared resolver pool.

### UDP

1. HEV lwIP emits UDP datagrams; with `socks5.udp: 'tcp'` it opens CMD `0x05` ("UDP-in-TCP") to the balancer and frames each datagram as `[datlen u16 BE][hdrlen u8][SOCKS5 addr][payload]`.
2. The clone's local SOCKS5 server opens an SSH `direct-tcpip` stream to badvpn udpgw (`udpgw.host:udpgw.port`, default `127.0.0.1:7300`), replies success, then bridges frames ↔ udpgw packets with one `udpgw.Session` per client connection (multiple destinations multiplexed by conversation ID, 20 s keepalives).
3. Domain destinations come from HEV's `mapdns` (see [tunnel-notes.md](tunnel-notes.md)); the clone resolves them to IP literals through `pool.LookupIP` (60 s positive / 10 s negative cache) because badvpn udpgw only accepts IP addresses. `disableDomainResolve` opts out and rejects domain destinations.

### DNS

- Android is told only the virtual DNS address (`198.18.0.2` by default). HEV's `mapdns` answers DNS inside the tunnel, mapping A/AAAA answers into `100.64.0.0/10`; the real UDP DNS destination is a `100.64.x.x` literal or a domain-mapped peer handled as above.
- DNSTT tunnel queries never use system DNS: resolver addresses are validated as literal `IP:port`, and all queries go through already-protected UDP sockets to those resolvers.

## Shared resolver pool

- One `pool.Pool` instance per engine start, shared by every clone transport and `LookupIP`.
- Each resolver owns a **connected UDP socket** created via `net.Dialer.Control` calling `protect(fd)` (Android `VpnService.protect`) so DNS traffic bypasses the TUN. A random fresh transaction ID is written into each outgoing copy and the original ID is restored on the response; a mutex-guarded pending map demultiplexes concurrent queries on the same socket.
- Responses are classified: `NOERROR` → success; `REFUSED`/`SERVFAIL` → immediate quarantine; TC/truncation/malformed/non-response → protocol failure; timeouts → timeout streak (`timeoutThreshold`); socket errors → network failure (`failureThreshold`).
- Quarantine uses exponential backoff with bounded symmetric jitter (`backoffBaseMs`, `backoffMaxMs`, `backoffJitter`). Expired quarantines are leased as a single half-open **probe** (`state=probing`); the probe is excluded from normal selection, and its success restores health while failure doubles the backoff. `Complete` ignores results whose lease epoch is stale after manual reset/quarantine/update.
- Policy (`pool.Settings`): `strategy`, `duplication`, `duplicationQps`, `duplicationBurst`, `queryTimeoutMs`, `backoffBaseMs`, `backoffMaxMs`, `backoffJitter`, `timeoutThreshold`, `failureThreshold`, `ewmaAlpha`, `hysteresis`, `initialRttMs`.
- Query duplication: after acquiring the primary route, if enabled and the primary is not a probe, a second resolver is selected from eligible candidates that still hold ≥1 token in its own bucket (refill rate `duplicationQps`, capacity `duplicationBurst`). The first `NOERROR` wins, the loser is cancelled and reported as `OutcomeCancel` (no health penalty).

## Clone lifecycle (fault isolation)

- `clone.Manager` supports live CRUD:
  - same ID + identical connection config → rename only, existing connection kept;
  - same ID + changed config → new clone validated, started and registered in the balancer **before** the old one is stopped, so the ID stays reachable;
  - `Remove` unregisters the upstream, closes relays using it, then stops the clone.
- `Clone.run()` loops: connect (routerTransport → DNSPacketConn → KCP → Noise → smux → SSH), monitor (smux close, SSH wait, 20 s `keepalive@openssh.com` with 10 s timeout), then reconnect with backoff 1 s → 30 s plus 0–250 ms jitter. First-connection failures set `state=error`; reconnect cycles count as `reconnects` and keep `state=reconnecting`. A clone error or auth failure never touches the pool or sibling clones.
- Tunnel teardown closes `DNSPacketConn` first (done channel), then the router transport (unblocks recvLoop and cancels in-flight pool queries), then smux/KCP/Noise, avoiding goroutine leaks.

## Local balancer

- Binds loopback only (`127.0.0.1:0` default). No-auth SOCKS5, CMD `0x01` and `0x05`.
- Upstream score = `max(ewmaHandshakeMs, 1) × (1 + 0.25·failStreak) × (1 + 0.05·activeRelays)`; during cooldown `1e9 + remainingMs` and cooled upstreams sort last. EWMA alpha = 0.3, initial 120 ms.
- One request races up to `maxAttempts` upstreams: the primary starts immediately, the next launches after `hedgeDelayMs` if no reply yet, and further attempts are launched as earlier ones fail. Transport failures increment `failStreak`; 2+ consecutive failures trigger exponential cooldown (`cooldownBaseMs` × 2^(streak−2), capped at `cooldownMaxMs`). A SOCKS error reply from a reachable clone does not penalize it.
- CONNECT relays run a stall watchdog (`stallTimeoutMs`, default 35 s, `-1` disables): if client bytes are awaiting an answer and nothing moved in either direction for the timeout, the relay is closed and the upstream penalized. UDP-in-TCP sessions are exempt.
- Socket tuning (`internal/nettune`): `TCP_NODELAY`, 256 KiB send/recv buffers, keepalive 15 s, Linux/Android `TCP_KEEPIDLE=15`, `TCP_KEEPINTVL=5`, `TCP_KEEPCNT=4`.

## Engine JSON contracts (`go-core/mobile` → `com.sharedpool.dnstt.mobile.Core`)

- `Core()` (from `func NewCore() *Core`), methods lower-camel-cased: `start(configJSON, protector)`, `stop()`, `isRunning()`, `pollJSON()`, `updateSettings(settingsJSON)`, `upsertClone(cloneJSON)`, `removeClone(id)`, `poolAction(requestJSON)`, `exportPool()`, `importPool(data, merge)`, `logs(requestJSON)`, `validateCloneJSON(cloneJSON)`, `defaultsJSON()`, `version()`. Go `error` returns become thrown Java exceptions, caught via `runCatching` in `EngineBridge`.
- Start config:
  ```json
  {
    "pool": { ...pool.Settings... },
    "resolvers": [{ "id": "r1", "addr": "1.1.1.1:53", "domainSuffix": "", "weight": 1 }],
    "clones": [{ "id": "clone-…", "name": "…", "domain": "t.example.com", "publicKey": "<64 hex>",
                 "ssh": { "addr": "127.0.0.1:22", "user": "…", "password": "…", "privateKey": "…",
                          "hostKeySha256": "…", "hostKeyAuthorizedKey": "…", "allowInsecureHostKey": false, "timeoutMs": 15000 },
                 "udpgw": { "host": "127.0.0.1", "port": 7300, "disableDomainResolve": false } }],
    "balancer": { "listenAddr": "127.0.0.1:0", "hedgeDelayMs": 250, "stallTimeoutMs": 35000,
                  "maxAttempts": 3, "cooldownBaseMs": 5000, "cooldownMaxMs": 60000, "dialTimeoutMs": 8000 },
    "logCapacity": 2000
  }
  ```
  Returns `{ "listenAddr", "socksPort", "startedAtMs" }`.
- `pollJSON()` returns `{ running, startedAtMs, uptimeMs, listenAddr, socksPort, pool: { settings, resolvers[], updatedMs }, clones[], balancer, aggregate: { txBytes, rxBytes, activeRelays }, logs: { count, dropped, oldestSeq, newestSeq } }`.
- `poolAction`: `{"action":"snapshot"}`, `quarantine {id,durationMs}`, `reset {id}`, `add {resolver}`, `update {id,resolver}`, `remove {id}`; all return the updated `PoolSnapshot`. Actions fail with `engine: not running` when disconnected, so offline Inspector edits go directly to `ProfileStore`.
- `validateCloneJSON` normalizes and validates a clone without starting it; the UI saves the normalized domain/key/SSH/udpgw fields.
- Log query: `{ level: "all|debug|info|warn|error", cloneId, afterSeq, limit }` → `{ entries[], nextCursor, oldestSeq, newestSeq, dropped, returned, truncated }`. `level` is a minimum severity (`debug < info < warn < error`).

## Android service lifecycle

- `DnsttVpnService` (`VpnService`, implements gomobile `Protector` via `protect(fd)`):
  1. `onCreate` immediately enters the foreground (`specialUse` type on API 34+) with a low-importance notification.
  2. `ACTION_START`/`ACTION_RESTART` → single-thread control executor: validate profile (`HevConfig.validate`) → `core.start(config, this)` → build TUN (`Builder`: MTU, IPv4/30, DNS, IPv4 default route, optional IPv6/64 + `::/0` route, `allowed`/`disallowed` app lists, skipping this package from the disallow list) → write HEV YAML under `filesDir` → `TProxyService.TProxyStartService(yamlPath, pfd.fd)`.
  3. Start the 1 Hz poller: `core.pollJSON()` → `RuntimeState.telemetry` + notification text (`↓/↑` rates computed from byte deltas, active relays, connected/total clones).
  4. Teardown (stop action, notification action, revoke, destroy, failure): stop HEV → close TUN `ParcelFileDescriptor` → `core.stop()` → clear telemetry/runtime state. Any start failure rolls back everything acquired and reports `VpnPhase.ERROR` with the reason.
- `MainActivity` owns VPN consent (`VpnService.prepare`) and requests `POST_NOTIFICATIONS` on API 33+.
- `ProfileStore` keeps named profiles (`pool`, `resolvers`, `clones`, `balancer`, `tun`) in app-private SharedPreferences. `ProfileMerge` copies each selected source clone N times (0–12) with unique IDs and provenance, and dedupes resolvers by endpoint+suffix.

## Testing

Go tests (`go test -race ./...`) cover:
- pool: Auto hysteresis, strategy behavior, REFUSED/SERVFAIL quarantine + single half-open probe recovery + failed-probe backoff, timeout streaks, protocol thresholds, manual controls, jitter/backoff bounds, duplication token buckets, import/export atomicity, concurrent shared-socket dispatch with snapshot readers, lookup query construction;
- clone: config validation/host-key pinning, backoff bounds, HEV UDP-in-TCP ↔ udpgw bridge round trip over in-memory streams with domain resolution + cache, direct-tcpip payload encoding, manager live CRUD keeping healthy siblings;
- balancer: config validation, hedged failover on stalled primary, dead-upstream failover, CONNECT stall detection, UDP-in-TCP exemption, upstream removal closing relays;
- udpgw: wire layout, IPv6/rebind round trip, keepalive, truncation, session multiplexing;
- logbuf and engine lifecycle/actions.

Android JVM unit tests cover profile merge and HEV config/YAML generation.
