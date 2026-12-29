# SharedPool DNSTT for Android

A production-oriented Android VPN client that turns ordinary DNS resolvers into a shared, self-healing pool for multiple fault-isolated [dnstt](https://www.bamsoftware.com/software/dnstt/) tunnels. Device traffic is captured by `VpnService`, routed through [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel) into a Go data plane (shared resolver pool → dnstt KCP + Noise clones → SSH direct-tcpip → [badvpn udpgw](https://github.com/ambrop72/badvpn) for UDP-over-TCP), and exposed with Compose dashboards, a live Pool Inspector, profile/clone management, logs and settings.

> **Status:** authored end-to-end; all builds and tests run in GitHub Actions (nothing is compiled locally). See [docs/build-and-signing.md](docs/build-and-signing.md).

## Feature overview

- **Shared single `SharedResolverPool`** (`go-core/pool`) used by every active clone:
  - per-resolver literal IP:port, optional domain suffix, one shared connected UDP socket with concurrent txid demultiplexing, EWMA RTT, capacity estimate, expiry/refused/servfail/timeout counters, streaks, quarantine expiry;
  - strategies `auto` (EWMA + capacity + hysteresis), `lowest_latency`, `weighted`, `round_robin`;
  - optional query duplication to a second resolver guarded by a per-resolver token bucket (QPS cap + burst budget);
  - closed-loop adaptation: silent-drop/timeout detection, immediate quarantine for `REFUSED`/`SERVFAIL`, threshold-based quarantine for timeouts/protocol/network failures, exponential backoff with bounded jitter, single half-open probe recovery, exclusion of quarantined resolvers from dispatch.
- **Fault-isolated dnstt + SSH clones** (`go-core/clone`): each clone owns a router transport over the pool, KCP (stream mode, nc=1), Noise NK, smux v2, an SSH client pinned by host-key fingerprint/authorized_keys (or explicit insecure opt-in), a clone-local SOCKS5 upstream (CONNECT via SSH direct-tcpip; HEV UDP-in-TCP CMD `0x05` bridged to badvpn udpgw), and reconnect backoff. Errors or auth drops in one clone never tear down the pool or sibling clones.
- **Local SOCKS5 balancer** (`go-core/balancer`): loopback-only, dynamically tracks clone upstreams, ranks by handshake EWMA × fail penalty × load (+ cooldown), hedges slow/failed dials across up to `maxAttempts` clones, detects stalled CONNECT relays, normalizes the SOCKS reply to `0.0.0.0:0`, keeps aggregate TX/RX/active-relay counters.
- **Android VPN** (`app/.../vpn`): foreground `DnsttVpnService` (special-use FGS), TUN with IPv4 default route + synthetic `/30` DNS, IPv6 address + default route for leak protection, per-app allow/disallow split tunneling, hev-socks5-tunnel YAML (UDP over TCP, mapdns), 1 Hz telemetry poller feeding notification + UI, rollback on any startup failure.
- **Compose UI**: Dashboard (connect/disconnect, quick profile switcher, throughput, uptime, TUN/HEV status, active clones), Pool Inspector (live states, EWMA/last RTT, capacity, weight, score, error counters, cooldown, quarantine/reset/edit, import/export), Profiles & Clones (profile CRUD/duplicate/merge with per-source clone counts, clone CRUD live while connected, ring-buffer logs with level/clone filters and share-sheet export), Settings (pool policy, balancer, TUN/HEV, split-tunnel app picker, UDPGW defaults, diagnostics + UDPGW native codec self-test).
- **Secret hygiene**: credentials never logged, sanitized errors for key parsing, log ring sanitizer, app-private storage with backup/device-transfer disabled, release minification keeps only JNI entry points.

## Repository layout

```
app/                                Android app (Kotlin, Compose, VpnService, JNI wrappers)
  src/main/java/com/sharedpool/dnstt/
    core/                           gomobile bridge, models, formatting, UDPGW JNI wrapper
    data/                           profile store + merge logic
    vpn/                            DnsttVpnService, HEV config, runtime state, controller
    ui/                             Compose screens (Dashboard, Pool, Profiles, Logs, Settings)
  src/main/java/hev/htproxy/        TProxyService.java (exact JNI class HEV expects)
  src/main/cpp/                     badvpn udpgw codec JNI bridge (CMake)
  src/test/                         JVM unit tests (profile merge, HEV config)
go-core/                            Go core (gomobile library)
  pool/                             shared resolver pool + UDP transport + LookupIP
  clone/                            dnstt/KCP/Noise/smux + SSH + clone-local SOCKS5 + udpgw bridge
  balancer/                         local hedged SOCKS5 balancer with stall detection
  udpgw/                            badvpn UDP gateway wire protocol + session multiplexer
  socks5/                           SOCKS5 + HEV UDP-in-TCP framing helpers
  logbuf/                           bounded sanitizing ring buffer
  engine/                           runtime wiring over JSON (config → telemetry)
  mobile/                           gomobile facade (`Core`, `Protector`)
  internal/dnstt/                   vendored CC0 libdnstt packages (dns, noise, turbotunnel, wire)
scripts/build-hev.sh                ndk-build hev-socks5-tunnel 2.21.0 → app/src/main/jniLibs
scripts/build-go-core.sh            gomobile bind → app/libs/go-core.aar
.github/workflows/                  CI (vet + race tests + Android build) and Release (signed APK)
docs/                               architecture, tunnel notes, build/signing, security
```

## Quick start (via GitHub Actions)

1. Push the repository to GitHub. CI (`Build debug APK`) runs on pushes to any branch, pull requests and manual dispatch:
   - **go**: `go mod tidy`, `go mod download`, `go vet ./...`, `go test -race ./...`;
   - **android**: installs SDK 35, build-tools 35.0.0, CMake 3.22.1 and NDK 28.2.13676358; builds HEV; builds `go-core.aar` with gomobile and verifies the generated bindings; generates the Gradle wrapper; runs `./gradlew assembleDebug testDebugUnitTest`; uploads the debug APK and AAR artifacts.
2. For a signed release, configure the repository secrets `ANDROID_KEYSTORE_BASE64`, `ANDROID_STORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD` (see [docs/build-and-signing.md](docs/build-and-signing.md)) and push a tag `v1.0.0`. The `Signed tag release` workflow builds, signs, verifies the APK signature with `apksigner`, removes the keystore from the runner, and attaches the APK to a GitHub Release.

## Using the app

1. Open **Profiles & Clones** → **Add clone**: enter the dnstt tunnel domain (`t.example.com`), the server's 64-hex public key, SSH endpoint/user/password or unencrypted private key, a host-key pin (`SHA256:…` fingerprint, 64-hex digest, or `authorized_keys` line), and the badvpn udpgw endpoint reachable from the SSH server (default `127.0.0.1:7300`).
2. Open **Pool Inspector** → **Add resolver**: add recursive resolvers (literal `IP:port`), optionally restricting a resolver to a domain suffix. Configure strategy/duplication/backoff in **Settings**.
3. Return to **Dashboard** → **Connect** → allow Android's VPN request. The foreground notification shows live throughput and clone/relay counts; the in-app dashboard mirrors it.
4. While connected:
   - Pool Inspector shows live health; **Quarantine 1m**, **Reset**, edit and delete apply live and are mirrored back to the active profile.
   - Editing a clone starts the replacement before stopping the old instance; renaming keeps the connection; deleting a clone removes only its upstream. Sibling clones and the pool are untouched.
   - Pool policy changes in Settings apply live. Balancer, TUN/HEV, IPv6 and split-tunnel changes require a reconnect (switch profile or disconnect/connect).
   - Logs stream from the Go ring buffer with level and clone filters; **Export** writes a text file shared through FileProvider.

## Documentation

- [Architecture](docs/architecture.md) — components, startup/teardown ordering, JSON contracts.
- [Tunnel notes](docs/tunnel-notes.md) — KCP + Noise jitter trade-offs, mobile MTU behavior, HEV mapdns / domain-mapped UDP replies, DNS/IPv6 leak protection.
- [Build & signing](docs/build-and-signing.md) — toolchain versions, scripts, CI, release secrets, troubleshooting.
- [Security & secret handling](docs/security.md) — credential storage, logging policy, host-key pinning, threat assumptions.
- [Third-party notices](THIRD_PARTY_NOTICES.md).

## License

No project-wide license file is included; add one before distributing. Third-party components retain their own licenses (see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)).
