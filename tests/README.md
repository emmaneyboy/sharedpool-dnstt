# Test matrix

Go tests live next to the packages they exercise (standard Go layout) and run in CI with the race detector:

```bash
cd go-core
go vet ./...
go test -race -count=1 -timeout=10m ./...
```

| Requirement | Test(s) | Location |
|---|---|---|
| Auto scoring hysteresis (keep within band, switch outside, switch on degradation) | `TestAutoHysteresisKeepsCurrentWithinBand` | `go-core/pool/pool_test.go` |
| Strategy selection (lowest latency, round robin, weighted, zone suffix eligibility) | `TestStrategies` | `go-core/pool/pool_test.go` |
| REFUSED / SERVFAIL immediate quarantine, exclusion, single half-open probe, recovery | `TestRefusedAndServfailQuarantineAndHalfOpenRecovery` | `go-core/pool/pool_test.go` |
| Failed half-open probe doubles backoff; timeout streak quarantine; protocol failure threshold; manual quarantine/reset; stale lease epochs | `TestFailedHalfOpenProbeDoublesBackoff`, `TestTimeoutStreakQuarantine`, `TestProtocolFailureThresholdAndManualControls` | `go-core/pool/pool_test.go` |
| Backoff jitter bounds and cap | `TestQuarantineJitterBounds`, `TestQuarantineBackoffCappedAtMax` | `go-core/pool/pool_test.go` |
| Duplication token bucket per resolver (QPS cap + burst) | `TestDuplicateTokenBucketPerResolver`, `TestDuplicateTokenBucketNotConsumedWhenDisabled` | `go-core/pool/pool_test.go` |
| Concurrent dispatch through the shared pool socket under `-race`, with concurrent snapshot readers | `TestExchangeSharedSocketConcurrent` | `go-core/pool/transport_test.go` |
| Transport classification / failover / duplication race / context cancel | `TestExchangeRefusedQuarantinesAndFailsOver`, `TestExchangeServfailAndTimeoutQuarantine`, `TestExchangeContextCancelIsNotAResolverFailure`, `TestExchangeDuplicationRacesTwoResolvers` | `go-core/pool/transport_test.go` |
| Pool import/export atomicity and CRUD validation | `TestImportExportRoundTrip`, `TestImportRejectsInvalidDocumentsAtomically`, `TestResolverCRUDAndSettingsValidation` | `go-core/pool/pool_test.go` |
| `LookupIP` over the shared pool (A/AAAA fallback, CNAME, NXDOMAIN healthy, EDNS0 query shape, malformed answers) | `TestLookupIPResolvesViaSharedPool`, `TestLookupIPHonorsQueryConstruction` | `go-core/pool/lookup_test.go` |
| Balancer hedged failover when primary stalls; dead-upstream failover | `TestBalancerHedgedFailoverWhenPrimaryStalls`, `TestBalancerFailoverOnDeadUpstream` | `go-core/balancer/balancer_test.go` |
| Balancer stall detection for CONNECT, exemption for UDP-in-TCP, upstream removal closes relays | `TestBalancerStallDetection`, `TestBalancerUDPInTCPNotStalled`, `TestRemoveUpstreamClosesItsRelays` | `go-core/balancer/balancer_test.go` |
| Clone config validation and SSH host-key pinning (base64 fingerprint, authorized_keys, insecure opt-in) | `TestConfigNormalizeAndValidate`, `TestHostKeyPinning` | `go-core/clone/clone_test.go` |
| HEV UDP-in-TCP ↔ badvpn udpgw bridge with mapdns domain resolution + cache | `TestBridgeUDPHEVRoundTrip`, `TestUDPDestinationResolutionAndCache` | `go-core/clone/clone_test.go` |
| Direct-tcpip payload encoding; live clone CRUD keeps healthy siblings | `TestDirectTCPIPPayloadEncoding`, `TestManagerLiveCRUDKeepsHealthySiblings` | `go-core/clone/clone_test.go` |
| UDPGW wire codec/session multiplexing | `TestEncodeIPv4WireLayout`, `TestEncodeIPv6AndRoundTrip`, `TestKeepaliveEncoding`, `TestDecodeRejectsTruncated`, `TestSessionMultiplexes`, `TestSessionKeepalive` | `go-core/udpgw/udpgw_test.go` |
| Log ring bounds, filtering, sanitization, pagination | `TestRing*` | `go-core/logbuf/logbuf_test.go` |
| Engine lifecycle, atomic startup validation, live settings/pool actions/logs | `TestEngine*` | `go-core/engine/engine_test.go` |
| Android JVM: profile merge (per-source clone counts, dedupe, ID collisions, clamping) and HEV config/YAML validation | `ProfileMergeTest`, `HevConfigTest` | `app/src/test/java/com/sharedpool/dnstt/` |

On-device diagnostics: Settings → "Run UDPGW native codec self-test" verifies the C JNI codec (`app/src/main/cpp/udpgw_bridge.c`) against the badvpn wire vectors.
