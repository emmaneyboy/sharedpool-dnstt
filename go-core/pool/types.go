package pool

import (
	"fmt"
	"math"
	"strings"
	"time"
)

// Strategy controls how the shared pool chooses a resolver for a query.
type Strategy string

const (
	// StrategyAuto scores resolvers by EWMA RTT, capacity and health, and keeps
	// the current resolver while it remains within the hysteresis band.
	StrategyAuto Strategy = "auto"
	// StrategyLowestLatency picks the eligible resolver with the lowest EWMA RTT.
	StrategyLowestLatency Strategy = "lowest_latency"
	// StrategyWeighted picks randomly, proportional to configured weight and health.
	StrategyWeighted Strategy = "weighted"
	// StrategyRoundRobin rotates through eligible resolvers in insertion order.
	StrategyRoundRobin Strategy = "round_robin"
)

// State is the externally visible health state of a resolver.
type State string

const (
	StateHealthy     State = "healthy"
	StateDegraded    State = "degraded"
	StateQuarantined State = "quarantined"
	StateProbing     State = "probing"
)

// FailureKind classifies a failed DNS exchange.
type FailureKind string

const (
	FailureRefused  FailureKind = "refused"
	FailureServfail FailureKind = "servfail"
	FailureTimeout  FailureKind = "timeout"
	FailureProtocol FailureKind = "protocol"
	FailureNetwork  FailureKind = "network"
)

// Outcome is the result reported for a route lease.
type Outcome int

const (
	OutcomeCancel Outcome = iota
	OutcomeSuccess
	OutcomeFailure
)

// Settings is the tunable policy of the shared pool. JSON tags are shared with
// the Android settings screen and the exported pool format.
type Settings struct {
	Strategy         Strategy `json:"strategy"`
	Duplication      bool     `json:"duplication"`
	DuplicationQPS   float64  `json:"duplicationQps"`
	DuplicationBurst int      `json:"duplicationBurst"`
	QueryTimeoutMs   int      `json:"queryTimeoutMs"`
	BackoffBaseMs    int64    `json:"backoffBaseMs"`
	BackoffMaxMs     int64    `json:"backoffMaxMs"`
	BackoffJitter    float64  `json:"backoffJitter"`
	TimeoutThreshold int      `json:"timeoutThreshold"`
	FailureThreshold int      `json:"failureThreshold"`
	EWMAAlpha        float64  `json:"ewmaAlpha"`
	Hysteresis       float64  `json:"hysteresis"`
	InitialRTTMs     float64  `json:"initialRttMs"`
	// TransportWorkers is the number of DNS queries each clone keeps in flight.
	// It is read when a clone (re)connects.
	TransportWorkers int `json:"transportWorkers"`
	// TCPNoDelay toggles TCP_NODELAY and socket tuning on the local loopback
	// TCP sockets used by the balancer and the clone-local SOCKS5 listeners.
	// It is read when a clone (re)connects or the balancer is created.
	TCPNoDelay bool `json:"tcpNoDelay"`
	// KCPLowLatency selects the aggressive KCP timing profile (nodelay=1,
	// 10 ms flush interval, resend=2, congestion window still off) instead of
	// the conservative dnstt-compatible defaults. It is read when a clone
	// (re)connects.
	KCPLowLatency bool `json:"kcpLowLatency"`
	// SendBufferBytes and RecvBufferBytes set SO_SNDBUF/SO_RCVBUF on the local
	// loopback TCP sockets (balancer and clone-local SOCKS listeners). Larger
	// buffers keep the SSH/KCP pipeline fed on high-latency links. Read when a
	// clone (re)connects or the balancer is created.
	SendBufferBytes int `json:"sendBufferBytes"`
	RecvBufferBytes int `json:"recvBufferBytes"`
	// MuxEnabled turns the smux v2 stream multiplexer over the dnstt tunnel on
	// or off. When off, the SSH connection runs directly over Noise/KCP. Read
	// when a clone (re)connects.
	MuxEnabled bool `json:"muxEnabled"`
	// SmuxStreamBufferKb is the per-stream smux buffer (MaxStreamBuffer) in KiB.
	// Used only when MuxEnabled is true. Read when a clone (re)connects.
	SmuxStreamBufferKb int `json:"smuxStreamBufferKb"`
	// KCPWindowSize is the KCP send/receive window in segments. Larger windows
	// allow more data in flight over high-BDP DNS tunnels. Read when a clone
	// (re)connects.
	KCPWindowSize int `json:"kcpWindowSize"`
	// TCPConcurrency and UDPConcurrency cap the simultaneous clone-local TCP
	// streams and UDP-in-TCP sessions per clone. 0 means unlimited. Read when a
	// new stream/session is opened.
	TCPConcurrency int `json:"tcpConcurrency"`
	UDPConcurrency int `json:"udpConcurrency"`
	// RejectQuic drops UDP port 443 (QUIC) traffic so apps fall back to TCP.
	// Useful when UDP-over-TCP tunnels handle QUIC poorly. Read when a UDP
	// session starts.
	RejectQuic bool `json:"rejectQuic"`
}

// DefaultSettings returns production-oriented defaults.
func DefaultSettings() Settings {
	return Settings{
		Strategy:         StrategyAuto,
		Duplication:      false,
		DuplicationQPS:   2,
		DuplicationBurst: 4,
		QueryTimeoutMs:   3000,
		BackoffBaseMs:    2000,
		BackoffMaxMs:     300000,
		BackoffJitter:    0.20,
		TimeoutThreshold: 2,
		FailureThreshold: 2,
		EWMAAlpha:        0.25,
		Hysteresis:       0.15,
		InitialRTTMs:     180,
		TransportWorkers:   32,
		TCPNoDelay:         true,
		KCPLowLatency:      false,
		SendBufferBytes:    256 * 1024,
		RecvBufferBytes:    256 * 1024,
		MuxEnabled:         true,
		SmuxStreamBufferKb: 1024,
		KCPWindowSize:      64,
		TCPConcurrency:     0,
		UDPConcurrency:     0,
		RejectQuic:         false,
	}
}

// Normalize fills in defaults for zero-valued optional fields. It is used when
// importing partial settings.
func (s Settings) Normalize() Settings {
	d := DefaultSettings()
	if s.Strategy == "" {
		s.Strategy = d.Strategy
	}
	if s.DuplicationQPS == 0 {
		s.DuplicationQPS = d.DuplicationQPS
	}
	if s.DuplicationBurst == 0 {
		s.DuplicationBurst = d.DuplicationBurst
	}
	if s.QueryTimeoutMs == 0 {
		s.QueryTimeoutMs = d.QueryTimeoutMs
	}
	if s.BackoffBaseMs == 0 {
		s.BackoffBaseMs = d.BackoffBaseMs
	}
	if s.BackoffMaxMs == 0 {
		s.BackoffMaxMs = d.BackoffMaxMs
	}
	if s.TimeoutThreshold == 0 {
		s.TimeoutThreshold = d.TimeoutThreshold
	}
	if s.FailureThreshold == 0 {
		s.FailureThreshold = d.FailureThreshold
	}
	if s.EWMAAlpha == 0 {
		s.EWMAAlpha = d.EWMAAlpha
	}
	if s.InitialRTTMs == 0 {
		s.InitialRTTMs = d.InitialRTTMs
	}
	if s.TransportWorkers == 0 {
		s.TransportWorkers = d.TransportWorkers
	}
	if s.SendBufferBytes == 0 {
		s.SendBufferBytes = d.SendBufferBytes
	}
	if s.RecvBufferBytes == 0 {
		s.RecvBufferBytes = d.RecvBufferBytes
	}
	if s.SmuxStreamBufferKb == 0 {
		s.SmuxStreamBufferKb = d.SmuxStreamBufferKb
	}
	if s.KCPWindowSize == 0 {
		s.KCPWindowSize = d.KCPWindowSize
	}
	// BackoffJitter, Hysteresis, TCPConcurrency and UDPConcurrency legitimately
	// allow zero, so they are not defaulted here.
	return s
}

// Validate checks that settings are internally consistent and within safe
// operating bounds.
func (s Settings) Validate() error {
	switch s.Strategy {
	case StrategyAuto, StrategyLowestLatency, StrategyWeighted, StrategyRoundRobin:
	default:
		return fmt.Errorf("pool: unsupported strategy %q", s.Strategy)
	}
	if s.DuplicationQPS <= 0 || s.DuplicationQPS > 1000 || math.IsNaN(s.DuplicationQPS) || math.IsInf(s.DuplicationQPS, 0) {
		return fmt.Errorf("pool: duplicationQps must be in (0, 1000]")
	}
	if s.DuplicationBurst < 1 || s.DuplicationBurst > 1000 {
		return fmt.Errorf("pool: duplicationBurst must be in [1, 1000]")
	}
	if s.QueryTimeoutMs < 100 || s.QueryTimeoutMs > 60000 {
		return fmt.Errorf("pool: queryTimeoutMs must be in [100, 60000]")
	}
	if s.BackoffBaseMs < 100 || s.BackoffBaseMs > 3600000 {
		return fmt.Errorf("pool: backoffBaseMs must be in [100, 3600000]")
	}
	if s.BackoffMaxMs < s.BackoffBaseMs || s.BackoffMaxMs > 86400000 {
		return fmt.Errorf("pool: backoffMaxMs must be >= backoffBaseMs and <= 86400000")
	}
	if s.BackoffJitter < 0 || s.BackoffJitter > 1 || math.IsNaN(s.BackoffJitter) {
		return fmt.Errorf("pool: backoffJitter must be in [0, 1]")
	}
	if s.TimeoutThreshold < 1 || s.TimeoutThreshold > 100 {
		return fmt.Errorf("pool: timeoutThreshold must be in [1, 100]")
	}
	if s.FailureThreshold < 1 || s.FailureThreshold > 100 {
		return fmt.Errorf("pool: failureThreshold must be in [1, 100]")
	}
	if s.EWMAAlpha <= 0 || s.EWMAAlpha > 1 || math.IsNaN(s.EWMAAlpha) {
		return fmt.Errorf("pool: ewmaAlpha must be in (0, 1]")
	}
	if s.Hysteresis < 0 || s.Hysteresis > 1 || math.IsNaN(s.Hysteresis) {
		return fmt.Errorf("pool: hysteresis must be in [0, 1]")
	}
	if s.InitialRTTMs < 1 || s.InitialRTTMs > 10000 || math.IsNaN(s.InitialRTTMs) {
		return fmt.Errorf("pool: initialRttMs must be in [1, 10000]")
	}
	if s.TransportWorkers < 1 || s.TransportWorkers > 64 {
		return fmt.Errorf("pool: transportWorkers must be in [1, 64]")
	}
	if s.SendBufferBytes < 4096 || s.SendBufferBytes > 8*1024*1024 {
		return fmt.Errorf("pool: sendBufferBytes must be in [4096, 8388608]")
	}
	if s.RecvBufferBytes < 4096 || s.RecvBufferBytes > 8*1024*1024 {
		return fmt.Errorf("pool: recvBufferBytes must be in [4096, 8388608]")
	}
	if s.SmuxStreamBufferKb < 16 || s.SmuxStreamBufferKb > 8192 {
		return fmt.Errorf("pool: smuxStreamBufferKb must be in [16, 8192]")
	}
	if s.KCPWindowSize < 8 || s.KCPWindowSize > 256 {
		return fmt.Errorf("pool: kcpWindowSize must be in [8, 256]")
	}
	if s.TCPConcurrency < 0 || s.TCPConcurrency > 4096 {
		return fmt.Errorf("pool: tcpConcurrency must be in [0, 4096]")
	}
	if s.UDPConcurrency < 0 || s.UDPConcurrency > 4096 {
		return fmt.Errorf("pool: udpConcurrency must be in [0, 4096]")
	}
	return nil
}

// ResolverConfig is the user-supplied description of one upstream resolver.
// Addr must be a literal IP and port so resolver bootstrap never needs DNS.
type ResolverConfig struct {
	ID           string  `json:"id"`
	Addr         string  `json:"addr"`
	DomainSuffix string  `json:"domainSuffix,omitempty"`
	Weight       float64 `json:"weight,omitempty"`
}

// ResolverSnapshot is the Inspector/export representation of a resolver.
type ResolverSnapshot struct {
	ID                  string  `json:"id"`
	Addr                string  `json:"addr"`
	DomainSuffix        string  `json:"domainSuffix,omitempty"`
	State               string  `json:"state"`
	EWMARttMs           float64 `json:"ewmaRttMs"`
	LastRttMs           float64 `json:"lastRttMs"`
	CapacityQPS         float64 `json:"capacityQps"`
	Weight              float64 `json:"weight"`
	Score               float64 `json:"score"`
	Successes           uint64  `json:"successes"`
	Failures            uint64  `json:"failures"`
	Timeouts            uint64  `json:"timeouts"`
	Refused             uint64  `json:"refused"`
	Servfail            uint64  `json:"servfail"`
	TimeoutStreak       int     `json:"timeoutStreak"`
	FailStreak          int     `json:"failStreak"`
	InFlight            int     `json:"inFlight"`
	QuarantineUntilMs   int64   `json:"quarantineUntilMs"`
	CooldownRemainingMs int64   `json:"cooldownRemainingMs"`
	LastError           string  `json:"lastError,omitempty"`
	LastUsedMs          int64   `json:"lastUsedMs"`
}

// PoolSnapshot is a point-in-time view of the pool for the Inspector.
type PoolSnapshot struct {
	Settings  Settings           `json:"settings"`
	Resolvers []ResolverSnapshot `json:"resolvers"`
	UpdatedMs int64              `json:"updatedMs"`
}

// ExportState is the portable pool document produced by Export and consumed by
// Import. It contains resolver configuration, live health metrics and policy.
type ExportState struct {
	Version      int                `json:"version"`
	ExportedAtMs int64              `json:"exportedAtMs"`
	Settings     Settings           `json:"settings"`
	Resolvers    []ResolverSnapshot `json:"resolvers"`
}

const exportVersion = 1

func normalizeSuffix(s string) string {
	s = strings.TrimSpace(strings.ToLower(s))
	s = strings.Trim(s, ".")
	return s
}

func (r ResolverConfig) normalizedWeight() (float64, error) {
	w := r.Weight
	if w == 0 {
		w = 1
	}
	if w < 0.01 || w > 100 || math.IsNaN(w) || math.IsInf(w, 0) {
		return 0, fmt.Errorf("pool: resolver weight must be in [0.01, 100]")
	}
	return w, nil
}

// Clock is the time source used by the pool. Tests inject a fake clock.
type Clock func() time.Time

// RandFloat returns a value in [0, 1). Tests inject a deterministic source.
type RandFloat func() float64

// Logger receives low-volume pool diagnostics. It must not be called while the
// pool mutex is held.
type Logger func(level, format string, args ...interface{})
