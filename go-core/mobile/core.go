// Package mobile is the gomobile-bound facade over the Go engine. Every method
// exchanges JSON documents with the Android client so new telemetry fields can
// be added without changing the generated JNI signatures.
//
// Generated with:
//
//	gomobile bind -javapkg=com.sharedpool.dnstt -target=android/arm64,android/arm,android/amd64,android/386 -o app/libs/go-core.aar ./mobile
package mobile

import (
	"encoding/json"
	"fmt"
	"strings"

	"github.com/sharedpool/dnstt-android/go-core/clone"
	"github.com/sharedpool/dnstt-android/go-core/engine"
	"github.com/sharedpool/dnstt-android/go-core/pool"
)

// Core owns one engine instance. It is safe for concurrent use: all exported
// methods synchronize through the engine.
type Core struct {
	eng *engine.Engine
}

// NewCore creates an idle core with no network resources.
func NewCore() *Core {
	return &Core{eng: engine.New()}
}

// Protector marks underlay sockets so they bypass the Android VPN. It is
// implemented on the Java side by the app's VpnService; gomobile maps Go `int`
// to Java `long`, so the generated interface method is `boolean protect(long)`.
//
// The interface deliberately lives in this bound package: gomobile bind only
// generates proxies for types declared in the packages passed on its command
// line, so a method parameter typed as pool.Protector would be skipped.
type Protector interface {
	Protect(fd int) bool
}

// poolProtector adapts the bound Protector interface to pool.Protector.
type poolProtector struct {
	p Protector
}

func (a poolProtector) Protect(fd int) bool { return a.p.Protect(fd) }

func mustJSON(v interface{}) string {
	b, err := json.Marshal(v)
	if err != nil {
		return "{}"
	}
	return string(b)
}

// DefaultsJSON returns recommended pool, balancer and TUN defaults as JSON.
func (c *Core) DefaultsJSON() string {
	return mustJSON(engine.Defaults())
}

// Start validates configJSON and launches the pool, balancer and clones.
// protector (implemented by the Android VpnService) marks resolver UDP sockets
// so they bypass the TUN. The returned JSON contains the balancer listen
// address and SOCKS port for HEV.
func (c *Core) Start(configJSON string, protector Protector) (string, error) {
	var cfg engine.Config
	if err := json.Unmarshal([]byte(configJSON), &cfg); err != nil {
		return "", fmt.Errorf("core: invalid config JSON: %w", err)
	}
	var pp pool.Protector
	if protector != nil {
		pp = poolProtector{p: protector}
	}
	info, err := c.eng.Start(cfg, pp)
	if err != nil {
		return "", err
	}
	return mustJSON(info), nil
}

// Stop tears down all clones, the balancer and the resolver pool.
func (c *Core) Stop() error {
	return c.eng.Stop()
}

// IsRunning reports whether the engine is active.
func (c *Core) IsRunning() bool {
	return c.eng.Poll().Running
}

// UpdateSettings applies pool policy changes live (strategy, duplication,
// backoff bounds, hysteresis, timeouts) without restarting clones.
func (c *Core) UpdateSettings(settingsJSON string) error {
	return c.eng.UpdateSettings(settingsJSON)
}

// UpsertClone creates or updates one clone live. The returned JSON is the
// clone's status snapshot.
func (c *Core) UpsertClone(cloneJSON string) (string, error) {
	return c.eng.UpsertClone(cloneJSON)
}

// RemoveClone stops and removes one clone; siblings and the shared pool keep
// running.
func (c *Core) RemoveClone(id string) error {
	return c.eng.RemoveClone(id)
}

// PoolAction performs an Inspector mutation. requestJSON actions: "snapshot",
// "quarantine" {id, durationMs}, "reset" {id}, "add" {resolver}, "update"
// {id, resolver}, "remove" {id}. It returns the updated PoolSnapshot JSON.
func (c *Core) PoolAction(requestJSON string) (string, error) {
	return c.eng.PoolAction(requestJSON)
}

// ExportPool returns the portable pool document (settings, resolvers, health).
func (c *Core) ExportPool() (string, error) {
	return c.eng.ExportPool()
}

// ImportPool restores or merges a pool document produced by ExportPool.
func (c *Core) ImportPool(data string, merge bool) error {
	return c.eng.ImportPool(data, merge)
}

// Logs returns filtered log entries as JSON. requestJSON fields: level
// ("debug"|"info"|"warn"|"error"|"all"), cloneId, afterSeq, limit.
func (c *Core) Logs(requestJSON string) (string, error) {
	return c.eng.Logs(requestJSON)
}

// PollJSON returns telemetry as JSON: pool snapshot, clone statuses, balancer
// stats, aggregate TX/RX and log ring statistics.
func (c *Core) PollJSON() string {
	return mustJSON(c.eng.Poll())
}

// ValidateCloneJSON normalizes and validates a clone configuration without
// starting it. It returns the normalized JSON.
func (c *Core) ValidateCloneJSON(cloneJSON string) (string, error) {
	var cfg clone.Config
	if err := json.Unmarshal([]byte(cloneJSON), &cfg); err != nil {
		return "", fmt.Errorf("core: invalid clone JSON: %w", err)
	}
	cfg = cfg.Normalize()
	// Validation requires an ID; generate a placeholder for unsaved drafts.
	if strings.TrimSpace(cfg.ID) == "" {
		cfg.ID = "draft"
	}
	if err := cfg.Validate(); err != nil {
		return "", err
	}
	return mustJSON(cfg), nil
}

// Version identifies the Go core build; the Android client displays it in
// diagnostics.
func (c *Core) Version() string {
	return "1.0.0"
}
