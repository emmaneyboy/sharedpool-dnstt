package clone

import (
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"sync"

	"github.com/sharedpool/dnstt-android/go-core/pool"
)

// UpstreamRegistry receives clone-local SOCKS5 addresses as clones come and go.
// The local balancer implements this interface.
type UpstreamRegistry interface {
	UpsertUpstream(id, addr string)
	RemoveUpstream(id string)
}

// ManagerLogFunc receives diagnostics with an explicit clone ID (empty for
// manager-level messages).
type ManagerLogFunc func(level, cloneID, format string, args ...interface{})

// Manager owns all clones for the engine. It supports live CRUD: adding or
// editing one clone never stops healthy sibling clones, and every clone shares
// the same *pool.Pool.
type Manager struct {
	mu       sync.Mutex
	p        *pool.Pool
	registry UpstreamRegistry
	logf     ManagerLogFunc
	clones   map[string]*Clone
	order    []string
	closed   bool
}

// NewManager creates an empty clone manager bound to the shared pool.
func NewManager(p *pool.Pool, registry UpstreamRegistry, logf ManagerLogFunc) *Manager {
	if logf == nil {
		logf = func(string, string, string, ...interface{}) {}
	}
	return &Manager{
		p:        p,
		registry: registry,
		logf:     logf,
		clones:   make(map[string]*Clone),
	}
}

func newCloneID() string {
	var b [4]byte
	if _, err := rand.Read(b[:]); err != nil {
		return "clone"
	}
	return "clone-" + hex.EncodeToString(b[:])
}

func (m *Manager) logFor(cfgID string) LogFunc {
	return func(level, format string, args ...interface{}) {
		m.logf(level, cfgID, format, args...)
	}
}

// Upsert creates a new clone or updates an existing one. Updating only the
// display name keeps the live connection untouched. Changing tunnel, SSH or
// UDPGW settings replaces only that clone: the new instance is validated and
// started before the old one is stopped, and sibling clones are unaffected.
func (m *Manager) Upsert(cfg Config) (Status, error) {
	cfg = cfg.Normalize()
	if cfg.ID == "" {
		cfg.ID = newCloneID()
		cfg = cfg.Normalize()
	}
	if err := cfg.Validate(); err != nil {
		return Status{}, err
	}

	m.mu.Lock()
	defer m.mu.Unlock()
	if m.closed {
		return Status{}, errors.New("clone: manager is closed")
	}
	old := m.clones[cfg.ID]
	if old != nil && sameConnectionConfig(old.Config(), cfg) {
		old.SetName(cfg.Name)
		if cfg.Name != "" {
			m.logf("info", cfg.ID, "clone %s renamed to %q (connection kept)", cfg.ID, cfg.Name)
		}
		return old.Status(), nil
	}

	next, err := New(cfg, m.p, m.logFor(cfg.ID))
	if err != nil {
		return Status{}, err
	}
	// Start the replacement before stopping the old instance so the clone ID
	// keeps a reachable upstream throughout a live edit.
	next.Start()
	if m.registry != nil {
		m.registry.UpsertUpstream(cfg.ID, next.SocksAddr())
	}
	if old != nil {
		old.Stop()
		m.logf("info", cfg.ID, "clone %s reconfigured; connection restarted", cfg.ID)
	} else {
		m.clones[cfg.ID] = next
		m.order = append(m.order, cfg.ID)
		m.logf("info", cfg.ID, "clone %s added (domain %s, ssh %s)", cfg.ID, cfg.Domain, cfg.SSH.Addr)
	}
	m.clones[cfg.ID] = next
	return next.Status(), nil
}

func sameConnectionConfig(a, b Config) bool {
	return a.Domain == b.Domain &&
		a.PublicKey == b.PublicKey &&
		a.SSH == b.SSH &&
		a.UDPGW == b.UDPGW
}

// Remove stops a clone and removes its upstream from the balancer. Other clones
// and the shared pool are untouched.
func (m *Manager) Remove(id string) error {
	m.mu.Lock()
	c, ok := m.clones[id]
	if !ok {
		m.mu.Unlock()
		return fmt.Errorf("clone: %q not found", id)
	}
	delete(m.clones, id)
	for i, v := range m.order {
		if v == id {
			m.order = append(m.order[:i], m.order[i+1:]...)
			break
		}
	}
	m.mu.Unlock()

	if m.registry != nil {
		m.registry.RemoveUpstream(id)
	}
	c.Stop()
	m.logf("info", id, "clone %s removed", id)
	return nil
}

// Statuses returns snapshots in insertion order.
func (m *Manager) Statuses() []Status {
	m.mu.Lock()
	clones := make([]*Clone, 0, len(m.order))
	for _, id := range m.order {
		if c := m.clones[id]; c != nil {
			clones = append(clones, c)
		}
	}
	m.mu.Unlock()
	out := make([]Status, 0, len(clones))
	for _, c := range clones {
		out = append(out, c.Status())
	}
	return out
}

// Count returns the number of configured clones.
func (m *Manager) Count() int {
	m.mu.Lock()
	defer m.mu.Unlock()
	return len(m.clones)
}

// StopAll stops every clone and unregisters all upstreams. It is called on
// engine shutdown after the manager is marked closed.
func (m *Manager) StopAll() {
	m.mu.Lock()
	if m.closed {
		m.mu.Unlock()
		return
	}
	m.closed = true
	clones := make([]*Clone, 0, len(m.order))
	for _, id := range m.order {
		if c := m.clones[id]; c != nil {
			clones = append(clones, c)
			if m.registry != nil {
				m.registry.RemoveUpstream(id)
			}
		}
	}
	m.clones = make(map[string]*Clone)
	m.order = nil
	m.mu.Unlock()
	for _, c := range clones {
		c.Stop()
	}
}
