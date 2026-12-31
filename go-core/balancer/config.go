// Package balancer implements the local SOCKS5 balancer that aggregates the
// clone-local SOCKS5 upstreams. HEV's socks5-tunnel connects to this listener,
// so all device traffic is spread across healthy clones with latency-aware
// selection, hedged non-blocking failover and stall detection.
package balancer

import (
	"fmt"
	"net"
	"strconv"
	"strings"
)

// Strategy selects how upstream clones are ordered for new requests.
const (
	// StrategyAuto orders clones by a score of EWMA handshake latency, health
	// and active relay count.
	StrategyAuto = "auto"
	// StrategyLowestLatency starts from the clone with the lowest EWMA
	// handshake latency.
	StrategyLowestLatency = "lowest_latency"
	// StrategyRoundRobin rotates the starting clone for each new request.
	StrategyRoundRobin = "round_robin"
	// StrategyLeastConnections starts from the clone with the fewest active
	// relays.
	StrategyLeastConnections = "least_connections"
	// StrategyRandom picks a random starting clone for each new request.
	StrategyRandom = "random"
)

// Config controls the local balancer and its failover heuristics.
type Config struct {
	// Strategy is the upstream selection method (default "auto"). Every method
	// keeps health cooldowns and hedged failover.
	Strategy string `json:"strategy,omitempty"`
	// TCPNoDelay toggles TCP_NODELAY on the balancer's TCP sockets. nil = true.
	TCPNoDelay *bool `json:"tcpNoDelay,omitempty"`
	// SendBufferBytes and RecvBufferBytes set SO_SNDBUF/SO_RCVBUF on the
	// balancer's TCP sockets. 0 = engine uses the pool-wide buffer settings.
	SendBufferBytes int `json:"sendBufferBytes,omitempty"`
	RecvBufferBytes int `json:"recvBufferBytes,omitempty"`
	// ListenAddr must be loopback (127.0.0.1 / localhost). Port 0 picks a free port.
	ListenAddr string `json:"listenAddr,omitempty"`
	// HedgeDelayMs is how long the balancer waits for the primary upstream's
	// SOCKS reply before starting the next upstream concurrently. 0 = default.
	HedgeDelayMs int `json:"hedgeDelayMs,omitempty"`
	// StallTimeoutMs closes a CONNECT relay when client bytes are awaiting a
	// response and no bytes moved in either direction for this long. -1 disables.
	// 0 = default (35s). Applies only to TCP CONNECT, never to CMD 0x05.
	StallTimeoutMs int `json:"stallTimeoutMs,omitempty"`
	// MaxAttempts is the maximum number of clones tried for one request (default 3).
	MaxAttempts int `json:"maxAttempts,omitempty"`
	// CooldownBaseMs/CooldownMaxMs bound the per-upstream penalty cooldown.
	CooldownBaseMs int `json:"cooldownBaseMs,omitempty"`
	CooldownMaxMs  int `json:"cooldownMaxMs,omitempty"`
	// DialTimeoutMs bounds one upstream attempt including its SOCKS handshake.
	DialTimeoutMs int `json:"dialTimeoutMs,omitempty"`
}

// DefaultConfig returns production defaults.
func DefaultConfig() Config {
	noDelay := true
	return Config{
		Strategy:       StrategyAuto,
		TCPNoDelay:     &noDelay,
		ListenAddr:     "127.0.0.1:0",
		HedgeDelayMs:   250,
		StallTimeoutMs: 35000,
		MaxAttempts:    3,
		CooldownBaseMs: 5000,
		CooldownMaxMs:  60000,
		DialTimeoutMs:  8000,
	}
}

// Normalize fills zero-valued optional fields with defaults. Negative
// StallTimeoutMs is preserved to disable stall detection.
func (c Config) Normalize() Config {
	d := DefaultConfig()
	if strings.TrimSpace(c.Strategy) == "" {
		c.Strategy = d.Strategy
	}
	if strings.TrimSpace(c.ListenAddr) == "" {
		c.ListenAddr = d.ListenAddr
	}
	if c.HedgeDelayMs == 0 {
		c.HedgeDelayMs = d.HedgeDelayMs
	}
	if c.StallTimeoutMs == 0 {
		c.StallTimeoutMs = d.StallTimeoutMs
	}
	if c.MaxAttempts == 0 {
		c.MaxAttempts = d.MaxAttempts
	}
	if c.CooldownBaseMs == 0 {
		c.CooldownBaseMs = d.CooldownBaseMs
	}
	if c.CooldownMaxMs == 0 {
		c.CooldownMaxMs = d.CooldownMaxMs
	}
	if c.DialTimeoutMs == 0 {
		c.DialTimeoutMs = d.DialTimeoutMs
	}
	return c
}

// Validate checks the configuration and enforces loopback-only listening.
func (c Config) Validate() error {
	switch c.Strategy {
	case StrategyAuto, StrategyLowestLatency, StrategyRoundRobin, StrategyLeastConnections, StrategyRandom:
	default:
		return fmt.Errorf("balancer: unsupported strategy %q", c.Strategy)
	}
	host, portStr, err := net.SplitHostPort(c.ListenAddr)
	if err != nil {
		return fmt.Errorf("balancer: listenAddr must be host:port: %w", err)
	}
	if host != "127.0.0.1" && host != "localhost" {
		return fmt.Errorf("balancer: listenAddr must bind loopback (127.0.0.1), got %q", host)
	}
	port, err := strconv.ParseUint(portStr, 10, 16)
	if err != nil {
		return fmt.Errorf("balancer: invalid listen port %q", portStr)
	}
	_ = port
	if c.HedgeDelayMs < 10 || c.HedgeDelayMs > 10000 {
		return fmt.Errorf("balancer: hedgeDelayMs must be in [10, 10000]")
	}
	if c.StallTimeoutMs != -1 && (c.StallTimeoutMs < 1000 || c.StallTimeoutMs > 600000) {
		return fmt.Errorf("balancer: stallTimeoutMs must be -1 (disabled) or in [1000, 600000]")
	}
	if c.MaxAttempts < 1 || c.MaxAttempts > 8 {
		return fmt.Errorf("balancer: maxAttempts must be in [1, 8]")
	}
	if c.CooldownBaseMs < 100 || c.CooldownBaseMs > 600000 {
		return fmt.Errorf("balancer: cooldownBaseMs must be in [100, 600000]")
	}
	if c.CooldownMaxMs < c.CooldownBaseMs || c.CooldownMaxMs > 3600000 {
		return fmt.Errorf("balancer: cooldownMaxMs must be >= cooldownBaseMs and <= 3600000")
	}
	if c.DialTimeoutMs < 200 || c.DialTimeoutMs > 60000 {
		return fmt.Errorf("balancer: dialTimeoutMs must be in [200, 60000]")
	}
	if c.SendBufferBytes != 0 && (c.SendBufferBytes < 4096 || c.SendBufferBytes > 8*1024*1024) {
		return fmt.Errorf("balancer: sendBufferBytes must be 0 or in [4096, 8388608]")
	}
	if c.RecvBufferBytes != 0 && (c.RecvBufferBytes < 4096 || c.RecvBufferBytes > 8*1024*1024) {
		return fmt.Errorf("balancer: recvBufferBytes must be 0 or in [4096, 8388608]")
	}
	return nil
}
