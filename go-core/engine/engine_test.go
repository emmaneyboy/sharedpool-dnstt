package engine

import (
	"encoding/json"
	"strings"
	"testing"

	"github.com/sharedpool/dnstt-android/go-core/balancer"
	"github.com/sharedpool/dnstt-android/go-core/clone"
	"github.com/sharedpool/dnstt-android/go-core/logbuf"
	"github.com/sharedpool/dnstt-android/go-core/pool"
)

func TestDefaultsMatchAndroidTunnelPlan(t *testing.T) {
	d := Defaults()
	if d.TUN.MTU != 1400 || d.TUN.IPv4Address != "198.18.0.1" || d.TUN.IPv6Address != "fc00::1" || d.TUN.DNSAddress != "198.18.0.2" {
		t.Fatalf("TUN defaults = %+v", d.TUN)
	}
	if d.TUN.MapDNSNet != "100.64.0.0" || d.TUN.MapDNSMask != "255.192.0.0" {
		t.Fatalf("mapdns defaults = %+v", d.TUN)
	}
	if err := d.Pool.Validate(); err != nil {
		t.Fatalf("default pool settings invalid: %v", err)
	}
	if err := d.Balancer.Normalize().Validate(); err != nil {
		t.Fatalf("default balancer config invalid: %v", err)
	}
	if d.Balancer.HedgeDelayMs != 250 || d.Balancer.StallTimeoutMs != 35000 || d.Balancer.MaxAttempts != 3 {
		t.Fatalf("balancer defaults = %+v", d.Balancer)
	}
}

func baseConfig() Config {
	return Config{
		Pool: pool.DefaultSettings(),
		Resolvers: []pool.ResolverConfig{
			{ID: "r1", Addr: "192.0.2.1:53"},
			{ID: "r2", Addr: "192.0.2.2:53"},
		},
		Balancer: balancer.DefaultConfig(),
	}
}

func TestEngineStartStopLifecycleAndDefaults(t *testing.T) {
	e := New()
	if got := e.Poll(); got.Running || len(got.Clones) != 0 || len(got.Pool.Resolvers) != 0 || got.Balancer.Upstreams == nil || got.Pool.Settings.Strategy == "" {
		t.Fatalf("idle poll = %+v", got)
	}
	if err := e.Stop(); err != nil {
		t.Fatalf("Stop on idle engine: %v", err)
	}
	if _, err := e.UpsertClone("{}"); err == nil {
		t.Fatal("UpsertClone on idle engine should fail")
	}
	if _, err := e.ExportPool(); err == nil {
		t.Fatal("ExportPool on idle engine should fail")
	}

	info, err := e.Start(baseConfig(), nil)
	if err != nil {
		t.Fatalf("Start: %v", err)
	}
	if !strings.HasPrefix(info.ListenAddr, "127.0.0.1:") || info.SocksPort == 0 || info.StartedAtMs == 0 {
		t.Fatalf("Start info = %+v", info)
	}
	if _, err := e.Start(baseConfig(), nil); err == nil {
		t.Fatal("second Start while running should fail")
	}

	telem := e.Poll()
	if !telem.Running || telem.ListenAddr != info.ListenAddr || telem.SocksPort != info.SocksPort {
		t.Fatalf("running poll = %+v", telem)
	}
	if len(telem.Pool.Resolvers) != 2 || telem.Pool.Resolvers[0].ID != "r1" || telem.Pool.Resolvers[0].Addr != "192.0.2.1:53" {
		t.Fatalf("startup resolvers not preserved: %+v", telem.Pool.Resolvers)
	}
	if telem.Pool.Settings.Strategy != pool.StrategyAuto {
		t.Fatalf("pool strategy = %q", telem.Pool.Settings.Strategy)
	}
	if telem.Balancer.ListenAddr != info.ListenAddr {
		t.Fatalf("balancer listen = %q, want %q", telem.Balancer.ListenAddr, info.ListenAddr)
	}
	if telem.Aggregate.TxBytes != 0 || telem.Aggregate.RxBytes != 0 {
		t.Fatalf("fresh aggregate = %+v", telem.Aggregate)
	}

	// Engine startup is logged and visible through the log API.
	rawLogs, err := e.Logs(`{"level":"info","limit":50}`)
	if err != nil {
		t.Fatalf("Logs: %v", err)
	}
	var lr logbuf.Result
	if err := json.Unmarshal([]byte(rawLogs), &lr); err != nil {
		t.Fatalf("Logs JSON: %v", err)
	}
	found := false
	for _, entry := range lr.Entries {
		if entry.Source == "engine" && strings.Contains(entry.Message, "engine started") {
			found = true
		}
	}
	if !found {
		t.Fatalf("startup log missing: %+v", lr.Entries)
	}
	if _, err := e.Logs(`{not json`); err == nil {
		t.Fatal("invalid log query JSON should fail")
	}

	if err := e.Stop(); err != nil {
		t.Fatalf("Stop: %v", err)
	}
	after := e.Poll()
	if after.Running || after.ListenAddr != "" || after.Clones == nil || len(after.Pool.Resolvers) != 0 {
		t.Fatalf("poll after Stop = %+v", after)
	}
	if err := e.Stop(); err != nil {
		t.Fatalf("second Stop should be idempotent: %v", err)
	}

	// Restart works and keeps previously logged engine history until replaced
	// by the new Start's log ring.
	info2, err := e.Start(baseConfig(), nil)
	if err != nil {
		t.Fatalf("restart: %v", err)
	}
	if info2.StartedAtMs == 0 || !e.Poll().Running {
		t.Fatalf("restart info = %+v", info2)
	}
	_ = e.Stop()
}

func TestEngineStartValidationIsAtomic(t *testing.T) {
	badConfigs := []struct {
		name string
		cfg  func() Config
	}{
		{"bad pool settings", func() Config {
			c := baseConfig()
			c.Pool.Strategy = "bogus"
			return c
		}},
		{"non-loopback balancer", func() Config {
			c := baseConfig()
			c.Balancer.ListenAddr = "0.0.0.0:1080"
			return c
		}},
		{"duplicate resolver id", func() Config {
			c := baseConfig()
			c.Resolvers = append(c.Resolvers, pool.ResolverConfig{ID: "r1", Addr: "192.0.2.3:53"})
			return c
		}},
		{"resolver hostname instead of IP", func() Config {
			c := baseConfig()
			c.Resolvers[0].Addr = "dns.example.com:53"
			return c
		}},
	}
	for _, tc := range badConfigs {
		t.Run(tc.name, func(t *testing.T) {
			e := New()
			if _, err := e.Start(tc.cfg(), nil); err == nil {
				_ = e.Stop()
				t.Fatalf("Start accepted %s", tc.name)
			}
			if e.Poll().Running {
				t.Fatal("engine left running after failed Start")
			}
		})
	}

	// A configured clone with an invalid domain fails Start and rolls back the
	// pool and balancer.
	e := New()
	c := baseConfig()
	c.Clones = []clone.Config{{
		ID:        "bad",
		Domain:    "not valid domain!",
		PublicKey: strings.Repeat("ab", 32),
		SSH: clone.SSHConfig{
			Addr:                 "127.0.0.1:22",
			User:                 "u",
			Password:             "p",
			AllowInsecureHostKey: true,
		},
	}}
	if _, err := e.Start(c, nil); err == nil {
		_ = e.Stop()
		t.Fatal("Start with invalid clone should fail")
	}
	if e.Poll().Running {
		t.Fatal("engine running after clone validation failure")
	}
	// A clone without an ID is also rejected: IDs are generated by the UI /
	// manager, not the engine startup document.
	c = baseConfig()
	validNoID := clone.Config{
		Domain:    "t.example.com",
		PublicKey: strings.Repeat("ab", 32),
		SSH: clone.SSHConfig{
			Addr:                 "127.0.0.1:22",
			User:                 "u",
			Password:             "p",
			AllowInsecureHostKey: true,
		},
	}
	c.Clones = []clone.Config{validNoID}
	if _, err := e.Start(c, nil); err == nil {
		_ = e.Stop()
		t.Fatal("Start with clone missing id should fail")
	}
}

func TestEnginePoolActionsSettingsAndLogs(t *testing.T) {
	e := New()
	if _, err := e.Start(baseConfig(), nil); err != nil {
		t.Fatal(err)
	}
	defer e.Stop()

	// Settings update applies live and rejects invalid input.
	updated := pool.DefaultSettings()
	updated.Strategy = pool.StrategyLowestLatency
	updated.Duplication = true
	updated.DuplicationQPS = 5
	updated.DuplicationBurst = 7
	updated.Hysteresis = 0.3
	raw, _ := json.Marshal(updated)
	if err := e.UpdateSettings(string(raw)); err != nil {
		t.Fatalf("UpdateSettings: %v", err)
	}
	if got := e.Poll().Pool.Settings; got.Strategy != pool.StrategyLowestLatency || !got.Duplication || got.DuplicationQPS != 5 || got.DuplicationBurst != 7 || got.Hysteresis != 0.3 {
		t.Fatalf("settings after update = %+v", got)
	}
	if err := e.UpdateSettings(`{"strategy":"wrong"}`); err == nil {
		t.Fatal("invalid settings accepted")
	}
	if err := e.UpdateSettings(`not json`); err == nil {
		t.Fatal("malformed settings JSON accepted")
	}
	if got := e.Poll().Pool.Settings.Strategy; got != pool.StrategyLowestLatency {
		t.Fatalf("failed update changed strategy to %q", got)
	}

	// PoolAction snapshot and mutations.
	snapJSON, err := e.PoolAction(`{"action":"snapshot"}`)
	if err != nil {
		t.Fatal(err)
	}
	var snap pool.PoolSnapshot
	if err := json.Unmarshal([]byte(snapJSON), &snap); err != nil || len(snap.Resolvers) != 2 {
		t.Fatalf("snapshot = %s (err %v)", snapJSON, err)
	}
	if _, err := e.PoolAction(`{"action":"quarantine","id":"r1","durationMs":60000}`); err != nil {
		t.Fatalf("quarantine: %v", err)
	}
	if r := findResolver(t, e.Poll().Pool, "r1"); r.State != string(pool.StateQuarantined) || r.CooldownRemainingMs <= 0 {
		t.Fatalf("r1 after quarantine = %+v", r)
	}
	if _, err := e.PoolAction(`{"action":"reset","id":"r1"}`); err != nil {
		t.Fatalf("reset: %v", err)
	}
	if r := findResolver(t, e.Poll().Pool, "r1"); r.State != string(pool.StateHealthy) || r.CooldownRemainingMs != 0 {
		t.Fatalf("r1 after reset = %+v", r)
	}
	if _, err := e.PoolAction(`{"action":"add","resolver":{"id":"r3","addr":"192.0.2.3:53","domainSuffix":"t.example.com","weight":2}}`); err != nil {
		t.Fatalf("add: %v", err)
	}
	if r := findResolver(t, e.Poll().Pool, "r3"); r.Addr != "192.0.2.3:53" || r.DomainSuffix != "t.example.com" || r.Weight != 2 {
		t.Fatalf("added r3 = %+v", r)
	}
	if _, err := e.PoolAction(`{"action":"update","id":"r3","resolver":{"addr":"192.0.2.4:53","weight":3}}`); err != nil {
		t.Fatalf("update: %v", err)
	}
	if r := findResolver(t, e.Poll().Pool, "r3"); r.Addr != "192.0.2.4:53" || r.Weight != 3 {
		t.Fatalf("updated r3 = %+v", r)
	}
	if _, err := e.PoolAction(`{"action":"remove","id":"r3"}`); err != nil {
		t.Fatalf("remove: %v", err)
	}
	if got := len(e.Poll().Pool.Resolvers); got != 2 {
		t.Fatalf("resolver count after remove = %d, want 2", got)
	}
	for _, req := range []string{
		`{"action":"bogus"}`,
		`{"action":"quarantine"}`,
		`{"action":"reset","id":"missing"}`,
		`{"action":"add"}`,
		`{"action":"remove","id":"missing"}`,
		`not json`,
	} {
		if _, err := e.PoolAction(req); err == nil {
			t.Fatalf("PoolAction(%s) should fail", req)
		}
	}

	// Export / import round trip through the engine facade.
	exported, err := e.ExportPool()
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(exported, `"r1"`) || !strings.Contains(exported, `"version": 1`) {
		t.Fatalf("ExportPool missing expected content: %s", exported)
	}
	if err := e.ImportPool(exported, false); err != nil {
		t.Fatalf("ImportPool: %v", err)
	}
	if err := e.ImportPool(`{"version":99}`, false); err == nil {
		t.Fatal("ImportPool accepted unsupported version")
	}

	// Logs now include the settings and pool action lines with correct levels.
	res, err := e.Logs(`{"level":"warn"}`)
	if err != nil {
		t.Fatal(err)
	}
	var lr logbuf.Result
	if err := json.Unmarshal([]byte(res), &lr); err != nil {
		t.Fatal(err)
	}
	if lr.Returned == 0 {
		t.Fatalf("expected warn log entries, got %+v", lr)
	}
	for _, entry := range lr.Entries {
		if entry.Level != "warn" {
			t.Fatalf("warn filter returned %+v", entry)
		}
	}

	// Live clone API rejects invalid configs without disturbing the running engine.
	if _, err := e.UpsertClone(`{"id":"bad","domain":"","publicKey":"x"}`); err == nil {
		t.Fatal("UpsertClone accepted invalid config")
	}
	if _, err := e.UpsertClone(`not json`); err == nil {
		t.Fatal("UpsertClone accepted malformed JSON")
	}
	if err := e.RemoveClone("missing"); err == nil {
		t.Fatal("RemoveClone(missing) should fail")
	}
	if !e.Poll().Running {
		t.Fatal("engine stopped after rejected clone operations")
	}
}

func findResolver(t *testing.T, snap pool.PoolSnapshot, id string) pool.ResolverSnapshot {
	t.Helper()
	for _, r := range snap.Resolvers {
		if r.ID == id {
			return r
		}
	}
	t.Fatalf("resolver %q not found in %+v", id, snap.Resolvers)
	return pool.ResolverSnapshot{}
}
