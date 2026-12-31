package clone

import (
	"context"
	"errors"
	"fmt"
	"math/rand"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"time"

	"github.com/sharedpool/dnstt-android/go-core/pool"
	"golang.org/x/crypto/ssh"
)

// LogFunc receives clone-scoped diagnostic lines. Clone IDs are attached by the
// manager; secret material must never be passed here.
type LogFunc func(level, format string, args ...interface{})

// Clone states surfaced to the dashboard.
const (
	StateConnecting  = "connecting"
	StateRunning     = "running"
	StateReconnecting = "reconnecting"
	StateError       = "error"
	StateStopped     = "stopped"
)

// Status is the telemetry snapshot for one clone.
type Status struct {
	ID               string `json:"id"`
	Name             string `json:"name"`
	State            string `json:"state"`
	LastError        string `json:"lastError,omitempty"`
	SocksAddr        string `json:"socksAddr"`
	Domain           string `json:"domain"`
	SSHAddr          string `json:"sshAddr"`
	TunnelMTU        int    `json:"tunnelMtu"`
	ConnectedSinceMs int64  `json:"connectedSinceMs,omitempty"`
	Reconnects       uint64 `json:"reconnects"`
	LastResolver     string `json:"lastResolver,omitempty"`
	TxBytes          uint64 `json:"txBytes"`
	RxBytes          uint64 `json:"rxBytes"`
	ActiveStreams    int64  `json:"activeStreams"`
}

// Clone is one fault-isolated tunnel + SSH client with its own clone-local
// SOCKS5 upstream listener. Failures are contained to this Clone: its run loop
// reconnects with backoff while the shared pool and sibling clones continue.
type Clone struct {
	cfgMu sync.RWMutex
	cfg   Config

	pool *pool.Pool
	logf LogFunc

	ctx    context.Context
	cancel context.CancelFunc
	wg     sync.WaitGroup

	startOnce sync.Once
	stopOnce  sync.Once

	local *localServer
	addr  string

	curMu     sync.RWMutex
	sshClient *ssh.Client
	tun       *tunnel

	stateMu     sync.RWMutex
	state       string
	lastErr     string
	connectedAt time.Time
	reconnects  uint64
	lastRes     string

	txBytes       atomic.Uint64
	rxBytes       atomic.Uint64
	activeStreams atomic.Int64
	tcpStreams    atomic.Int64
	udpStreams    atomic.Int64
	conidSeq      atomic.Uint32

	cache *resolveCache
}

// New creates a Clone and binds its clone-local SOCKS5 listener on
// 127.0.0.1:0. Nothing is dialed until Start is called.
func New(cfg Config, p *pool.Pool, logf LogFunc) (*Clone, error) {
	if p == nil {
		return nil, errors.New("clone: pool is required")
	}
	cfg = cfg.Normalize()
	if err := cfg.Validate(); err != nil {
		return nil, err
	}
	if logf == nil {
		logf = func(string, string, ...interface{}) {}
	}
	local, err := newLocalServer()
	if err != nil {
		return nil, fmt.Errorf("clone: bind local SOCKS listener: %w", err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	c := &Clone{
		cfg:   cfg,
		pool:  p,
		logf:  logf,
		ctx:   ctx,
		cancel: cancel,
		local: local,
		addr:  local.ln.Addr().String(),
		state: StateStopped,
		cache: newResolveCache(),
	}
	c.conidSeq.Store(uint32(time.Now().UnixNano() & 0x7fff))
	return c, nil
}

// Config returns a copy of the clone configuration.
func (c *Clone) Config() Config {
	c.cfgMu.RLock()
	defer c.cfgMu.RUnlock()
	return c.cfg
}

// SetName changes only the display name, without disturbing the connection.
func (c *Clone) SetName(name string) {
	c.cfgMu.Lock()
	c.cfg.Name = name
	c.cfgMu.Unlock()
}

// SocksAddr is the stable 127.0.0.1 listener address of this clone.
func (c *Clone) SocksAddr() string { return c.addr }

// Start launches the local SOCKS server and the tunnel supervisor.
func (c *Clone) Start() {
	c.startOnce.Do(func() {
		c.setState(StateConnecting, "")
		c.wg.Add(2)
		go func() {
			defer c.wg.Done()
			c.acceptLoop()
		}()
		go func() {
			defer c.wg.Done()
			c.run()
		}()
	})
}

// Stop tears down the tunnel, SSH connection and listener. It is idempotent.
func (c *Clone) Stop() {
	c.stopOnce.Do(func() {
		c.cancel()
		c.local.Close()
		c.closeCurrent()
		c.wg.Wait()
		c.setState(StateStopped, "")
	})
}

// Status returns a point-in-time telemetry snapshot.
func (c *Clone) Status() Status {
	cfg := c.Config()
	c.stateMu.RLock()
	st := Status{
		ID:           cfg.ID,
		Name:         cfg.Name,
		State:        c.state,
		LastError:    c.lastErr,
		SocksAddr:    c.addr,
		Domain:       cfg.Domain,
		SSHAddr:      cfg.SSH.Addr,
		Reconnects:   c.reconnects,
		LastResolver: c.lastRes,
	}
	if !c.connectedAt.IsZero() {
		st.ConnectedSinceMs = c.connectedAt.UnixMilli()
	}
	c.stateMu.RUnlock()
	c.curMu.RLock()
	if c.tun != nil {
		st.TunnelMTU = c.tun.mtu
		if id := c.tun.lastResolver(); id != "" {
			st.LastResolver = id
		}
	}
	c.curMu.RUnlock()
	st.TxBytes = c.txBytes.Load()
	st.RxBytes = c.rxBytes.Load()
	st.ActiveStreams = c.activeStreams.Load()
	return st
}

func (c *Clone) setState(state, lastErr string) {
	c.stateMu.Lock()
	c.state = state
	c.lastErr = lastErr
	if state != StateRunning {
		c.connectedAt = time.Time{}
	}
	c.stateMu.Unlock()
}

func (c *Clone) stateSnapshot() (state, lastErr string) {
	c.stateMu.RLock()
	defer c.stateMu.RUnlock()
	return c.state, c.lastErr
}

func (c *Clone) noteReconnect(err error) {
	msg := "connection lost"
	if err != nil {
		msg = err.Error()
	}
	c.stateMu.Lock()
	c.state = StateReconnecting
	c.lastErr = truncate(msg, 300)
	c.reconnects++
	c.connectedAt = time.Time{}
	c.stateMu.Unlock()
}

func (c *Clone) noteConnectFailure(err error) {
	msg := "connect failed"
	if err != nil {
		msg = err.Error()
	}
	c.stateMu.Lock()
	c.state = StateError
	c.lastErr = truncate(msg, 300)
	c.connectedAt = time.Time{}
	c.stateMu.Unlock()
}

func truncate(s string, n int) string {
	if len(s) <= n {
		return s
	}
	return s[:n] + "…"
}

func (c *Clone) run() {
	attempt := 0
	everConnected := false
	for {
		if c.ctx.Err() != nil {
			return
		}
		cfg := c.Config()
		ctx, cancel := context.WithTimeout(c.ctx, c.connectTimeout(cfg))
		t, client, err := c.connect(ctx, cfg)
		cancel()
		if err != nil {
			if c.ctx.Err() != nil {
				return
			}
			if everConnected {
				// A failed reconnect attempt is a reconnect cycle; keep the
				// externally visible state as "reconnecting".
				c.noteReconnect(err)
				c.logf("warn", "clone %s reconnect failed: %v", cfg.ID, err)
			} else {
				c.noteConnectFailure(err)
				c.logf("warn", "clone %s connect failed: %v", cfg.ID, err)
			}
			delay := backoffDelay(attempt)
			attempt++
			if !c.sleep(delay) {
				return
			}
			continue
		}

		attempt = 0
		everConnected = true
		c.curMu.Lock()
		c.sshClient = client
		c.tun = t
		c.curMu.Unlock()
		c.stateMu.Lock()
		c.state = StateRunning
		c.lastErr = ""
		c.connectedAt = time.Now()
		c.lastRes = t.lastResolver()
		c.stateMu.Unlock()
		c.logf("info", "clone %s connected (mtu=%d)", cfg.ID, t.mtu)

		monErr := c.monitor(t, client)

		c.closeCurrent()
		if c.ctx.Err() != nil {
			return
		}
		if monErr == nil {
			monErr = errors.New("tunnel session ended")
		}
		c.noteReconnect(monErr)
		c.logf("warn", "clone %s disconnected: %v", cfg.ID, monErr)
		if !c.sleep(backoffDelay(0)) {
			return
		}
	}
}

func (c *Clone) currentError() string {
	_, e := c.stateSnapshot()
	return e
}

func (c *Clone) connectTimeout(cfg Config) time.Duration {
	t := time.Duration(cfg.SSH.TimeoutMs) * time.Millisecond
	t += 25 * time.Second
	if t < 35*time.Second {
		t = 35 * time.Second
	}
	if t > 2*time.Minute {
		t = 2 * time.Minute
	}
	return t
}

func (c *Clone) connect(ctx context.Context, cfg Config) (*tunnel, *ssh.Client, error) {
	t, err := dialTunnel(ctx, c.pool, cfg, c.logf)
	if err != nil {
		return nil, nil, err
	}
	client, err := t.openSSH(ctx, cfg)
	if err != nil {
		t.Close()
		return nil, nil, err
	}
	return t, client, nil
}

// monitor blocks until the tunnel/SSH session dies, an SSH keepalive fails, or
// the clone is stopped.
func (c *Clone) monitor(t *tunnel, client *ssh.Client) error {
	interval := time.Duration(DefaultKeepAliveSec) * time.Second
	keepAliveTimeout := 10 * time.Second
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	var smuxClosed <-chan struct{}
	if t.smuxSess != nil {
		smuxClosed = t.smuxSess.CloseChan()
	}
	clientDone := make(chan error, 1)
	go func() { clientDone <- client.Wait() }()
	for {
		select {
		case <-c.ctx.Done():
			return c.ctx.Err()
		case <-smuxClosed:
			return errors.New("tunnel closed")
		case err := <-clientDone:
			if err == nil {
				err = errors.New("SSH connection closed")
			}
			return err
		case <-ticker.C:
			// The keepalive reply shares one ordered stream with all payload, so
			// during a download it can sit behind seconds of queued data. Only
			// give up if the server has also gone silent.
			if err := sendKeepalive(c.ctx, client, keepAliveTimeout); err != nil && !t.receivedWithin(keepAliveTimeout) {
				return fmt.Errorf("keepalive: %w", err)
			}
		}
	}
}

func (c *Clone) closeCurrent() {
	c.curMu.Lock()
	client := c.sshClient
	t := c.tun
	c.sshClient = nil
	c.tun = nil
	c.curMu.Unlock()
	if client != nil {
		_ = client.Close()
	}
	if t != nil {
		t.Close()
	}
}

// sleep waits for d or until the clone is stopped. It reports false when stopped.
func (c *Clone) sleep(d time.Duration) bool {
	timer := time.NewTimer(d)
	defer timer.Stop()
	select {
	case <-c.ctx.Done():
		return false
	case <-timer.C:
		return true
	}
}

// backoffDelay is the clone reconnect backoff: 1s doubling to 30s with a small
// positive-only jitter so sibling clones do not synchronize reconnects.
func backoffDelay(attempt int) time.Duration {
	if attempt < 0 {
		attempt = 0
	}
	if attempt > 5 {
		attempt = 5
	}
	d := time.Second << uint(attempt)
	if d > 30*time.Second {
		d = 30 * time.Second
	}
	jitter := time.Duration(rand.Int63n(int64(250 * time.Millisecond)))
	return d + jitter
}

func (c *Clone) currentSSH() (*ssh.Client, error) {
	c.curMu.RLock()
	defer c.curMu.RUnlock()
	if c.sshClient == nil {
		return nil, errors.New("tunnel is not connected")
	}
	return c.sshClient, nil
}

func (c *Clone) addTx(n int64) { c.txBytes.Add(uint64(n)) }
func (c *Clone) addRx(n int64) { c.rxBytes.Add(uint64(n)) }

// ---- DNS resolution cache for HEV-mapped UDP destinations ----

type resolveEntry struct {
	ip  netip.Addr
	err string
	exp time.Time
}

type resolveCache struct {
	mu      sync.Mutex
	entries map[string]resolveEntry
}

func newResolveCache() *resolveCache {
	return &resolveCache{entries: make(map[string]resolveEntry)}
}

// resolveHost resolves a domain name learned from an HEV UDP-in-TCP frame via
// the shared resolver pool, caching positive answers for 60s and failures for
// 10s. badvpn udpgw only accepts numeric addresses, so this bridges HEV's
// domain-mapped datagrams to the gateway.
func (c *Clone) resolveHost(ctx context.Context, host string) (netip.Addr, error) {
	now := time.Now()
	c.cache.mu.Lock()
	if e, ok := c.cache.entries[host]; ok && now.Before(e.exp) {
		c.cache.mu.Unlock()
		if e.ip.IsValid() {
			return e.ip, nil
		}
		return netip.Addr{}, errors.New(e.err)
	}
	c.cache.mu.Unlock()

	lctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	ip, err := c.pool.LookupIP(lctx, host)
	cancel()

	c.cache.mu.Lock()
	if len(c.cache.entries) > 1024 {
		c.cache.entries = make(map[string]resolveEntry)
	}
	entry := resolveEntry{exp: now.Add(60 * time.Second)}
	if err != nil {
		entry = resolveEntry{err: "resolve " + host + ": " + err.Error(), exp: now.Add(10 * time.Second)}
	} else {
		entry.ip = ip.Unmap()
	}
	c.cache.entries[host] = entry
	c.cache.mu.Unlock()
	if err != nil {
		return netip.Addr{}, fmt.Errorf("resolve %s: %w", host, err)
	}
	return ip.Unmap(), nil
}

// keep net imported for future address helpers and compile-time interface checks
var _ net.Addr = dnsPacketAddr("")
