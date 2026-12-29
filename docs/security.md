# Security & secret handling

## Secret material

Secret material means SSH passwords, SSH private keys, any future tokens or proxy credentials, and signing keystores. The project enforces:

- **Never logged.** Clone configuration is never formatted into log lines. Errors from key parsing are replaced with static messages (`ssh.privateKey could not be parsed ...`, `ssh.hostKeyAuthorizedKey is not a valid authorized_keys line`) so key bytes cannot leak through error strings. The engine logs only clone IDs, domain names, SSH addresses, state transitions and sanitized error summaries (`clone.Status.LastError` is truncated to 300 bytes; auth failures from `golang.org/x/crypto/ssh` contain server messages, not the client's password or key). The log ring additionally truncates messages at 2048 bytes.
- **App-private storage.** Profiles (including credentials) are stored in `SharedPreferences` in the app's private data directory. `android:allowBackup="false"`, `android:fullBackupContent="false"` and `res/xml/data_extraction_rules.xml` exclude everything from cloud backup and device-to-device transfer. The `SharedPreferences` file is excluded from the log export.
- **Never included in exports or releases.** Pool export contains only settings and resolver health. Profile storage is not exported by the app. Release keystores live only in GitHub Actions secrets and are written to `$RUNNER_TEMP` during the release job.
- **No secrets in the repository.** `.gitignore` excludes `*.jks`, `*.keystore`, `*.p12`, `keystore.properties` and local build outputs.
- **Memory only for engine use.** `EngineBridge` passes credentials as JSON to the Go core inside the app process; they are not persisted elsewhere or printed by `toString()` usage in UI code (clone cards show only user, udpgw endpoint, host-key pinning mode and domain).

> Note: profile JSON (with credentials) is persisted in plain text inside the app-private SharedPreferences file because Android's Keystore-backed EncryptedSharedPreferences is deprecated and adds key-loss failure modes. Device security (screen lock, OS sandbox, non-rooted device) is the boundary for data at rest. Do not grant root, do not share Android backups of this app (disabled by default), and prefer private-key authentication with restricted keys where possible.

## SSH host-key pinning

- Each clone must specify either:
  - `hostKeySha256`: OpenSSH `SHA256:<base64>` fingerprint (padding optional), or a 64-character hex SHA-256 digest (colon/space separated allowed); or
  - `hostKeyAuthorizedKey`: an `authorized_keys` line (`ssh-ed25519 AAAA… comment`); or
  - `allowInsecureHostKey: true` explicitly, which disables verification and is shown as a warning in the UI.
- Pinning is enforced per clone in `buildSSHClientConfig`; a mismatch fails only that clone's connection. The SSH handshake runs inside the DNS tunnel, so the SSH endpoint address is interpreted on the tunnel exit host.

## Logging policy

- Logs are produced by the Go core (`logbuf.Ring`, capacity 2000 by default) and polled by the Android app every second while the Logs screen is visible; nothing is written to Android logcat except lifecycle warnings/errors that contain no credentials (e.g. `Start failed: <validation message>`).
- Log fields: sequence, timestamp, level, source (`engine`, `pool`, `balancer`, `clone:<id>`), clone ID and message. Messages describe state changes, resolver health events, balancer cooldowns/stalls and clone connect/reconnect outcomes.
- Level filtering treats `debug < info < warn < error` as minimum severity; `all` disables filtering. Clone filtering is by clone ID.
- Export writes the currently loaded entries plus filter metadata to `cacheDir/exports/sharedpool-logs-*.txt` and shares it through `FileProvider` (`${applicationId}.fileprovider`, `cache-path exports/`) with a read grant only.
- Ring eviction is tracked (`dropped`) and log queries support `afterSeq` cursors so the UI re-synchronizes if the ring is reset by a new engine start.

## Network security

- The balancer and every clone-local SOCKS5 listener bind loopback only; the balancer rejects non-loopback listen addresses. HEV connects to the balancer on `127.0.0.1`.
- The app declares `android:usesCleartextTraffic="false"`; no HTTP is used. SOCKS5 on loopback is unauthenticated no-auth and reachable only by apps on the same device with loopback access (the VPN already routes traffic from apps that could reach it; the listener is an ephemeral port).
- DNS resolver addresses must be literal IPs; hostnames are rejected so bootstrap never requires system DNS (which would leak or loop).
- Resolver UDP sockets bypass the VPN only via `VpnService.protect(fd)` and only connect to configured resolvers.
- The tunnel is dnstt (Noise NK over KCP over DNS) authenticated by the server public key; SSH inside it adds a second authentication layer pinned to the server host key. Traffic leaving the SSH server is only as private as the SSH server and DNS tunnel exit; see the dnstt project for the threat model of DNS tunnels (an on-path observer sees DNS queries to the resolver and can correlate timing/volume).

## Mobile-specific hardening

- `android:exported="false"` on the VPN service; it is protected by `BIND_VPN_SERVICE`. Only the launcher activity and the non-exported FileProvider are declared.
- Split-tunnel disallow lists always exclude this app's own package so the VPN's protected underlay sockets remain functional.
- IPv6 is captured with a default route by default; disabling leak protection shows a clear warning in the dashboard/settings.
- Foreground notification uses `VISIBILITY_PRIVATE` and low importance; it shows profile name, throughput, relays and clone counts only.
- Release builds enable R8 minification and resource shrinking; ProGuard keeps only the JNI-required classes/interfaces.

## Reporting

If you find a security issue in this app's code (for example a credential leak in logs or a host-key verification bypass), report it privately to the repository maintainers rather than opening a public issue with exploit details.
