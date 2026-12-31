// Package engine wires the shared resolver pool, clone manager and local
// balancer into one runtime controlled through JSON-friendly methods. It is the
// layer exposed to Android through gomobile.
package engine

import (
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"strconv"
	"sync"
	"time"

	"github.com/sharedpool/dnstt-android/go-core/balancer"
	"github.com/sharedpool/dnstt-android/go-core/clone"
	"github.com/sharedpool/dnstt-android/go-core/logbuf"
	"github.com/sharedpool/dnstt-android/go-core/pool"
)

// Config is the engine startup document.
type Config struct {
	Pool        pool.Settings          `json:"pool"`
	Resolvers   []pool.ResolverConfig  `json:"resolvers"`
	Clones      []clone.Config         `json:"clones"`
	Balancer    balancer.Config        `json:"balancer"`
	LogCapacity int                    `json:"logCapacity,omitempty"`
}

// Info is returned by Start.
type Info struct {
	ListenAddr  string `json:"listenAddr"`
	SocksPort   int    `json:"socksPort"`
	StartedAtMs int64  `json:"startedAtMs"`
}

// LogInfo summarises the ring buffer.
type LogInfo struct {
	Count     int    `json:"count"`
	Dropped   uint64 `json:"dropped"`
	OldestSeq uint64 `json:"oldestSeq"`
	NewestSeq uint64 `json:"newestSeq"`
}

// AggregateTraffic is the balancer-wide TX/RX counter pair.
type AggregateTraffic struct {
	TxBytes      uint64 `json:"txBytes"`
	RxBytes      uint64 `json:"rxBytes"`
	ActiveRelays int64  `json:"activeRelays"`
}

// Telemetry is returned by Poll. Slices are always non-nil so Kotlin/JSON
// consumers never have to handle null arrays.
type Telemetry struct {
	Running     bool                `json:"running"`
	StartedAtMs int64               `json:"startedAtMs,omitempty"`
	UptimeMs    int64               `json:"uptimeMs"`
	ListenAddr  string              `json:"listenAddr,omitempty"`
	SocksPort   int                 `json:"socksPort,omitempty"`
	Pool        pool.PoolSnapshot   `json:"pool"`
	Clones      []clone.Status      `json:"clones"`
	Balancer    balancer.Stats      `json:"balancer"`
	Aggregate   AggregateTraffic    `json:"aggregate"`
	Logs        LogInfo             `json:"logs"`
}

// TUNHints are recommended Android TUN parameters for first-run settings.
type TUNHints struct {
	MTU         int    `json:"mtu"`
	IPv4Address string `json:"ipv4Address"`
	IPv6Address string `json:"ipv6Address"`
	DNSAddress  string `json:"dnsAddress"`
	MapDNSNet   string `json:"mapdnsNetwork"`
	MapDNSMask  string `json:"mapdnsNetmask"`
}

// DefaultValues is returned by Defaults to seed the Android settings UI.
type DefaultValues struct {
	Pool     pool.Settings   `json:"pool"`
	Balancer balancer.Config `json:"balancer"`
	TUN      TUNHints        `json:"tun"`
}

// Engine is the process-wide runtime. A single Engine is expected per app
// process; Start/Stop may be called repeatedly.
type Engine struct {
	mu          sync.Mutex
	running     bool
	startedAt   time.Time
	balancerCfg balancer.Config
	p           *pool.Pool
	b           *balancer.Balancer
	clones      *clone.Manager

	// logsMu guards logs separately from mu because pool/balancer/clone
	// callbacks can log while engine operations are in flight.
	logsMu sync.RWMutex
	logs   *logbuf.Ring
}

// New creates an idle engine.
func New() *Engine { return &Engine{logs: logbuf.New(2000)} }

// Defaults returns the recommended default settings.
func Defaults() DefaultValues {
	return DefaultValues{
		Pool:     pool.DefaultSettings(),
		Balancer: balancer.DefaultConfig(),
		TUN: TUNHints{
			MTU:         1400,
			IPv4Address: "198.18.0.1",
			IPv6Address: "fc00::1",
			DNSAddress:  "198.18.0.2",
			MapDNSNet:   "100.64.0.0",
			MapDNSMask:  "255.192.0.0",
		},
	}
}

func (e *Engine) setLogs(r *logbuf.Ring) {
	e.logsMu.Lock()
	e.logs = r
	e.logsMu.Unlock()
}

func (e *Engine) getLogs() *logbuf.Ring {
	e.logsMu.RLock()
	defer e.logsMu.RUnlock()
	return e.logs
}

func (e *Engine) logLocked(level, source, cloneID, message string) {
	if r := e.getLogs(); r != nil {
		r.Add(time.Now().UnixMilli(), level, source, cloneID, message)
	}
}

func (e *Engine) logfLocked(level, source, cloneID, format string, args ...interface{}) {
	e.logLocked(level, source, cloneID, fmt.Sprintf(format, args...))
}

// Start validates the configuration, binds the local balancer, creates the
// shared resolver pool and launches every configured clone. Either everything
// starts or all partially-created resources are torn down again.
func (e *Engine) Start(cfg Config, protector pool.Protector) (Info, error) {
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.running {
		return Info{}, errors.New("engine: already running")
	}

	settings := cfg.Pool.Normalize()
	if err := settings.Validate(); err != nil {
		return Info{}, err
	}
	// Resolvers in the startup config may carry explicit IDs (uniqueness and
	// literal addresses are validated by pool.New) or leave them empty so that
	// stable IDs are generated.
	cloneCfgs := make([]clone.Config, 0, len(cfg.Clones))
	ids := make(map[string]struct{}, len(cfg.Clones))
	for _, cc := range cfg.Clones {
		cc = cc.Normalize()
		if cc.ID == "" {
			return Info{}, errors.New("engine: every clone requires an id")
		}
		if err := cc.Validate(); err != nil {
			return Info{}, err
		}
		if _, dup := ids[cc.ID]; dup {
			return Info{}, fmt.Errorf("engine: duplicate clone id %q", cc.ID)
		}
		ids[cc.ID] = struct{}{}
		cloneCfgs = append(cloneCfgs, cc)
	}
	bcfg := cfg.Balancer.Normalize()
	if bcfg.TCPNoDelay == nil {
		// The profile-wide TCP_NODELAY choice lives in pool settings; the
		// balancer follows it unless its own config sets it explicitly.
		v := settings.TCPNoDelay
		bcfg.TCPNoDelay = &v
	}
	if bcfg.SendBufferBytes == 0 {
		bcfg.SendBufferBytes = settings.SendBufferBytes
	}
	if bcfg.RecvBufferBytes == 0 {
		bcfg.RecvBufferBytes = settings.RecvBufferBytes
	}
	if err := bcfg.Validate(); err != nil {
		return Info{}, err
	}

	logs := logbuf.New(cfg.LogCapacity)
	prevLogs := e.getLogs()
	e.setLogs(logs)
	fail := func(err error) (Info, error) {
		e.setLogs(prevLogs)
		return Info{}, err
	}

	p, err := pool.New(settings, cfg.Resolvers,
		pool.WithProtector(protector),
		pool.WithLogger(func(level, format string, args ...interface{}) {
			e.logfLocked(level, "pool", "", format, args...)
		}),
	)
	if err != nil {
		return fail(err)
	}
	b, err := balancer.New(bcfg, func(level, format string, args ...interface{}) {
		e.logfLocked(level, "balancer", "", format, args...)
	})
	if err != nil {
		_ = p.Close()
		return fail(err)
	}
	mgr := clone.NewManager(p, b, func(level, cloneID, format string, args ...interface{}) {
		e.logfLocked(level, "clone:"+cloneID, cloneID, format, args...)
	})
	for _, cc := range cloneCfgs {
		if _, err := mgr.Upsert(cc); err != nil {
			mgr.StopAll()
			b.Close()
			_ = p.Close()
			return fail(err)
		}
	}

	e.p = p
	e.b = b
	e.clones = mgr
	e.balancerCfg = bcfg
	e.startedAt = time.Now()
	e.running = true
	info := Info{
		ListenAddr:  b.ListenAddr(),
		SocksPort:   portOf(b.ListenAddr()),
		StartedAtMs: e.startedAt.UnixMilli(),
	}
	e.logfLocked("info", "engine", "", "engine started: socks=%s poolResolvers=%d clones=%d", info.ListenAddr, len(cfg.Resolvers), len(cloneCfgs))
	return info, nil
}

func portOf(addr string) int {
	_, p, err := net.SplitHostPort(addr)
	if err != nil {
		return 0
	}
	n, _ := strconv.Atoi(p)
	return n
}

// Stop tears everything down in dependency order: clones (which unregister
// their upstreams), balancer, pool. Idempotent.
func (e *Engine) Stop() error {
	e.mu.Lock()
	defer e.mu.Unlock()
	if !e.running {
		return nil
	}
	e.logLocked("info", "engine", "", "engine stopping")
	mgr, b, p := e.clones, e.b, e.p
	e.running = false
	e.clones, e.b, e.p = nil, nil, nil
	if mgr != nil {
		mgr.StopAll()
	}
	if b != nil {
		b.Close()
	}
	if p != nil {
		_ = p.Close()
	}
	e.logLocked("info", "engine", "", "engine stopped")
	return nil
}

// UpdateSettings applies new resolver-pool policy (strategy, duplication caps,
// backoff bounds, hysteresis, timeouts) without restarting clones.
func (e *Engine) UpdateSettings(settingsJSON string) error {
	var s pool.Settings
	if err := json.Unmarshal([]byte(settingsJSON), &s); err != nil {
		return fmt.Errorf("engine: invalid settings JSON: %w", err)
	}
	s = s.Normalize()
	e.mu.Lock()
	defer e.mu.Unlock()
	if !e.running || e.p == nil {
		return errors.New("engine: not running")
	}
	if err := e.p.SetSettings(s); err != nil {
		return err
	}
	e.logfLocked("info", "engine", "", "settings updated: strategy=%s duplication=%v dupQps=%.2f dupBurst=%d hysteresis=%.2f", s.Strategy, s.Duplication, s.DuplicationQPS, s.DuplicationBurst, s.Hysteresis)
	return nil
}

// UpsertClone adds or updates one clone live and returns its status JSON.
func (e *Engine) UpsertClone(cloneJSON string) (string, error) {
	var cc clone.Config
	if err := json.Unmarshal([]byte(cloneJSON), &cc); err != nil {
		return "", fmt.Errorf("engine: invalid clone JSON: %w", err)
	}
	e.mu.Lock()
	mgr := e.clones
	running := e.running
	e.mu.Unlock()
	if !running || mgr == nil {
		return "", errors.New("engine: not running")
	}
	status, err := mgr.Upsert(cc)
	if err != nil {
		return "", err
	}
	out, err := json.Marshal(status)
	if err != nil {
		return "", err
	}
	return string(out), nil
}

// RemoveClone stops and removes one clone; sibling clones keep running.
func (e *Engine) RemoveClone(id string) error {
	e.mu.Lock()
	mgr := e.clones
	running := e.running
	e.mu.Unlock()
	if !running || mgr == nil {
		return errors.New("engine: not running")
	}
	return mgr.Remove(id)
}

type poolActionRequest struct {
	Action     string                 `json:"action"`
	ID         string                 `json:"id,omitempty"`
	DurationMs int64                  `json:"durationMs,omitempty"`
	Resolver   *pool.ResolverConfig   `json:"resolver,omitempty"`
}

// PoolAction performs a manual Inspector mutation: quarantine, reset, add,
// update, remove or snapshot. Returns the updated pool snapshot JSON.
func (e *Engine) PoolAction(requestJSON string) (string, error) {
	var req poolActionRequest
	if requestJSON != "" {
		if err := json.Unmarshal([]byte(requestJSON), &req); err != nil {
			return "", fmt.Errorf("engine: invalid pool action JSON: %w", err)
		}
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	if !e.running || e.p == nil {
		return "", errors.New("engine: not running")
	}
	switch req.Action {
	case "snapshot", "":
		// read-only
	case "quarantine":
		if req.ID == "" {
			return "", errors.New("engine: quarantine requires id")
		}
		d := time.Duration(req.DurationMs) * time.Millisecond
		if d <= 0 {
			d = time.Minute
		}
		if d > 24*time.Hour {
			d = 24 * time.Hour
		}
		if err := e.p.ManualQuarantine(req.ID, d); err != nil {
			return "", err
		}
		e.logfLocked("warn", "pool", "", "resolver %s manually quarantined for %s", req.ID, d)
	case "reset":
		if req.ID == "" {
			return "", errors.New("engine: reset requires id")
		}
		if err := e.p.ManualReset(req.ID); err != nil {
			return "", err
		}
		e.logfLocked("info", "pool", "", "resolver %s manually reset", req.ID)
	case "add":
		if req.Resolver == nil {
			return "", errors.New("engine: add requires resolver")
		}
		snap, err := e.p.AddResolver(*req.Resolver)
		if err != nil {
			return "", err
		}
		e.logfLocked("info", "pool", "", "resolver %s added (%s)", snap.ID, snap.Addr)
	case "update":
		if req.Resolver == nil {
			return "", errors.New("engine: update requires resolver")
		}
		if req.ID == "" {
			req.ID = req.Resolver.ID
		}
		if req.ID == "" {
			return "", errors.New("engine: update requires id")
		}
		if _, err := e.p.UpdateResolver(req.ID, *req.Resolver); err != nil {
			return "", err
		}
		e.logfLocked("info", "pool", "", "resolver %s updated", req.ID)
	case "remove":
		if req.ID == "" {
			return "", errors.New("engine: remove requires id")
		}
		if err := e.p.RemoveResolver(req.ID); err != nil {
			return "", err
		}
		e.logfLocked("info", "pool", "", "resolver %s removed", req.ID)
	default:
		return "", fmt.Errorf("engine: unknown pool action %q", req.Action)
	}
	out, err := json.Marshal(e.p.Snapshot())
	if err != nil {
		return "", err
	}
	return string(out), nil
}

// ExportPool returns the portable pool document (settings + resolvers + health).
func (e *Engine) ExportPool() (string, error) {
	e.mu.Lock()
	defer e.mu.Unlock()
	if !e.running || e.p == nil {
		return "", errors.New("engine: not running")
	}
	b, err := json.MarshalIndent(e.p.Export(), "", "  ")
	if err != nil {
		return "", err
	}
	return string(b), nil
}

// ImportPool replaces or merges the pool from an ExportPool document.
func (e *Engine) ImportPool(data string, merge bool) error {
	e.mu.Lock()
	defer e.mu.Unlock()
	if !e.running || e.p == nil {
		return errors.New("engine: not running")
	}
	if err := e.p.Import([]byte(data), merge); err != nil {
		return err
	}
	mode := "replaced"
	if merge {
		mode = "merged"
	}
	e.logfLocked("info", "pool", "", "pool imported (%s)", mode)
	return nil
}

// Logs returns filtered log entries as JSON. The result of this method is also
// the log export format used by the Android UI.
func (e *Engine) Logs(requestJSON string) (string, error) {
	var q logbuf.Query
	if requestJSON != "" {
		if err := json.Unmarshal([]byte(requestJSON), &q); err != nil {
			return "", fmt.Errorf("engine: invalid log query JSON: %w", err)
		}
	}
	logs := e.getLogs()
	if logs == nil {
		empty := logbuf.Result{Entries: []logbuf.Entry{}}
		out, _ := json.Marshal(empty)
		return string(out), nil
	}
	res := logs.Query(q)
	out, err := json.Marshal(res)
	if err != nil {
		return "", err
	}
	return string(out), nil
}

// Poll returns the full telemetry document for the dashboard and Inspector.
func (e *Engine) Poll() Telemetry {
	e.mu.Lock()
	running := e.running
	started := e.startedAt
	p, b, mgr, logs := e.p, e.b, e.clones, e.getLogs()
	listen := ""
	if b != nil {
		listen = b.ListenAddr()
	}
	settings := pool.DefaultSettings()
	if p != nil {
		settings = p.Settings()
	}
	var logInfo LogInfo
	if logs != nil {
		count, dropped, oldest, newest := logs.Stats()
		logInfo = LogInfo{Count: count, Dropped: dropped, OldestSeq: oldest, NewestSeq: newest}
	}
	e.mu.Unlock()

	t := Telemetry{
		Running:   running,
		Pool:      pool.PoolSnapshot{Settings: settings, Resolvers: []pool.ResolverSnapshot{}},
		Clones:    []clone.Status{},
		Balancer:  balancer.Stats{Upstreams: []balancer.UpstreamStat{}, ListenAddr: listen},
		Logs:      logInfo,
	}
	if !running {
		return t
	}
	t.StartedAtMs = started.UnixMilli()
	t.UptimeMs = time.Since(started).Milliseconds()
	t.ListenAddr = listen
	t.SocksPort = portOf(listen)
	if p != nil {
		t.Pool = p.Snapshot()
	}
	if mgr != nil {
		t.Clones = mgr.Statuses()
	}
	if b != nil {
		t.Balancer = b.Stats()
		t.Aggregate = AggregateTraffic{
			TxBytes:      t.Balancer.TxBytes,
			RxBytes:      t.Balancer.RxBytes,
			ActiveRelays: t.Balancer.ActiveRelays,
		}
	}
	return t
}
