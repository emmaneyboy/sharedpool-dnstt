package pool

import (
	"encoding/json"
	"errors"
	"strings"
	"sync"
	"testing"
	"time"
)

// fakeClock is a race-safe manually advanced clock for deterministic tests.
type fakeClock struct {
	mu  sync.Mutex
	now time.Time
}

func newFakeClock() *fakeClock {
	return &fakeClock{now: time.Unix(1700000000, 0)}
}

func (c *fakeClock) Now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.now
}

func (c *fakeClock) Advance(d time.Duration) {
	c.mu.Lock()
	c.now = c.now.Add(d)
	c.mu.Unlock()
}

func constRand(v float64) RandFloat { return func() float64 { return v } }

func testSettings() Settings {
	s := DefaultSettings()
	s.BackoffJitter = 0
	s.EWMAAlpha = 0.5
	s.InitialRTTMs = 200
	return s
}

func twoResolvers() []ResolverConfig {
	return []ResolverConfig{
		{ID: "a", Addr: "192.0.2.1:53"},
		{ID: "b", Addr: "192.0.2.2:53"},
	}
}

func newTestPool(t *testing.T, s Settings, cfgs []ResolverConfig) (*Pool, *fakeClock) {
	t.Helper()
	clock := newFakeClock()
	p, err := New(s, cfgs, WithClock(clock.Now), WithRand(constRand(0.5)))
	if err != nil {
		t.Fatalf("New: %v", err)
	}
	t.Cleanup(func() { _ = p.Close() })
	return p, clock
}

func mustAcquire(t *testing.T, p *Pool, zone string) Lease {
	t.Helper()
	l, err := p.AcquireRoute(zone)
	if err != nil {
		t.Fatalf("AcquireRoute(%q): %v", zone, err)
	}
	return l
}

func resolverSnap(t *testing.T, p *Pool, id string) ResolverSnapshot {
	t.Helper()
	for _, r := range p.Snapshot().Resolvers {
		if r.ID == id {
			return r
		}
	}
	t.Fatalf("resolver %q not in snapshot", id)
	return ResolverSnapshot{}
}

// TestAutoHysteresisKeepsCurrentWithinBand verifies the Auto strategy's
// hysteresis: a current resolver stays selected while a rival is only slightly
// better, and is replaced when it falls outside the band (or hysteresis is
// tightened).
func TestAutoHysteresisKeepsCurrentWithinBand(t *testing.T) {
	setup := func(t *testing.T, hysteresis float64) (*Pool, Lease) {
		t.Helper()
		s := testSettings()
		s.Strategy = StrategyAuto
		s.Hysteresis = hysteresis
		p, _ := newTestPool(t, s, twoResolvers())

		// Initial measurements: A (100ms) is better than B (110ms).
		p.RecordSuccess("a", 100*time.Millisecond)
		p.RecordSuccess("b", 110*time.Millisecond)
		first := mustAcquire(t, p, "t.example.com")
		if first.ID != "a" || first.Probe {
			t.Fatalf("initial route = %q (probe=%v), want a", first.ID, first.Probe)
		}
		p.Complete(first, OutcomeCancel, 0, "")

		// B improves to EWMA 100ms and a higher capacity estimate. Its score is
		// now ~7.4% lower than A's: inside a 15% hysteresis band, outside 5%.
		p.RecordSuccess("b", 90*time.Millisecond)
		sa := resolverSnap(t, p, "a")
		sb := resolverSnap(t, p, "b")
		if !(sb.Score < sa.Score) {
			t.Fatalf("expected B to score better: a=%f b=%f", sa.Score, sb.Score)
		}
		if ratio := sa.Score / sb.Score; ratio <= 1.05 || ratio >= 1.15 {
			t.Fatalf("test setup: score ratio %.4f should be in (1.05, 1.15)", ratio)
		}
		return p, first
	}

	t.Run("within band keeps current", func(t *testing.T) {
		p, _ := setup(t, 0.15)
		l := mustAcquire(t, p, "t.example.com")
		if l.ID != "a" {
			t.Fatalf("route with 15%% hysteresis = %q, want a (current)", l.ID)
		}
		p.Complete(l, OutcomeCancel, 0, "")
	})

	t.Run("tight band switches to better", func(t *testing.T) {
		p, _ := setup(t, 0.05)
		l := mustAcquire(t, p, "t.example.com")
		if l.ID != "b" {
			t.Fatalf("route with 5%% hysteresis = %q, want b (better score)", l.ID)
		}
		p.Complete(l, OutcomeCancel, 0, "")
	})

	t.Run("degradation outside band switches", func(t *testing.T) {
		p, _ := setup(t, 0.15)
		// One non-fatal failure pushes A's score outside the band.
		p.RecordFailure("a", FailureProtocol)
		if got := resolverSnap(t, p, "a").State; got != string(StateDegraded) {
			t.Fatalf("A state after one protocol failure = %q, want degraded", got)
		}
		l := mustAcquire(t, p, "t.example.com")
		if l.ID != "b" {
			t.Fatalf("route after A degraded = %q, want b", l.ID)
		}
		p.Complete(l, OutcomeCancel, 0, "")
	})
}

func TestStrategies(t *testing.T) {
	t.Run("lowest latency", func(t *testing.T) {
		s := testSettings()
		s.Strategy = StrategyLowestLatency
		p, _ := newTestPool(t, s, twoResolvers())
		p.RecordSuccess("a", 120*time.Millisecond)
		p.RecordSuccess("b", 40*time.Millisecond)
		for i := 0; i < 5; i++ {
			l := mustAcquire(t, p, "")
			if l.ID != "b" {
				t.Fatalf("pick %d = %q, want b", i, l.ID)
			}
			p.Complete(l, OutcomeCancel, 0, "")
		}
	})

	t.Run("round robin", func(t *testing.T) {
		s := testSettings()
		s.Strategy = StrategyRoundRobin
		p, _ := newTestPool(t, s, twoResolvers())
		var got []string
		for i := 0; i < 4; i++ {
			l := mustAcquire(t, p, "")
			got = append(got, l.ID)
			p.Complete(l, OutcomeCancel, 0, "")
		}
		want := []string{"a", "b", "a", "b"}
		for i := range want {
			if got[i] != want[i] {
				t.Fatalf("round robin sequence = %v, want %v", got, want)
			}
		}
	})

	t.Run("weighted respects weights", func(t *testing.T) {
		s := testSettings()
		s.Strategy = StrategyWeighted
		clock := newFakeClock()
		seq := []float64{0.10, 0.60, 0.60, 0.60, 0.60, 0.10}
		i := 0
		p, err := New(s, []ResolverConfig{
			{ID: "a", Addr: "192.0.2.1:53", Weight: 1},
			{ID: "b", Addr: "192.0.2.2:53", Weight: 3},
		}, WithClock(clock.Now), WithRand(func() float64 {
			v := seq[i%len(seq)]
			i++
			return v
		}))
		if err != nil {
			t.Fatal(err)
		}
		defer p.Close()
		// total weight = 4: rng 0.10 -> A (0..1), rng 0.60 -> B (1..4).
		counts := map[string]int{}
		for k := 0; k < 6; k++ {
			l := mustAcquire(t, p, "")
			counts[l.ID]++
			p.Complete(l, OutcomeCancel, 0, "")
		}
		if counts["a"] != 2 || counts["b"] != 4 {
			t.Fatalf("weighted counts = %v, want a=2 b=4", counts)
		}
	})

	t.Run("zone suffix filters eligibility", func(t *testing.T) {
		s := testSettings()
		s.Strategy = StrategyAuto
		p, _ := newTestPool(t, s, []ResolverConfig{
			{ID: "a", Addr: "192.0.2.1:53", DomainSuffix: "t.example.com"},
			{ID: "b", Addr: "192.0.2.2:53", DomainSuffix: "other.example"},
			{ID: "all", Addr: "192.0.2.3:53"},
		})
		p.RecordSuccess("b", 10*time.Millisecond) // fastest but wrong zone
		for i := 0; i < 5; i++ {
			l := mustAcquire(t, p, "x.t.example.com")
			if l.ID == "b" {
				t.Fatal("resolver with non-matching domain suffix was selected")
			}
			p.Complete(l, OutcomeCancel, 0, "")
		}
		if _, err := p.AcquireRoute("unmatched.example"); err != nil {
			// "all" (empty suffix) remains eligible for every zone.
			t.Fatalf("zone with wildcard resolver failed: %v", err)
		}
	})
}

// TestRefusedAndServfailQuarantineAndHalfOpenRecovery covers immediate
// quarantine on REFUSED/SERVFAIL, exclusion from dispatch, single half-open
// probe after cooldown expiry, and recovery on probe success.
func TestRefusedAndServfailQuarantineAndHalfOpenRecovery(t *testing.T) {
	for _, tc := range []struct {
		name string
		kind FailureKind
	}{
		{"refused", FailureRefused},
		{"servfail", FailureServfail},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s := testSettings()
			s.Strategy = StrategyAuto
			s.BackoffBaseMs = 1000
			s.BackoffMaxMs = 60000
			s.FailureThreshold = 5 // REFUSED/SERVFAIL quarantine immediately, ignoring threshold
			p, clock := newTestPool(t, s, twoResolvers())

			l := mustAcquire(t, p, "")
			if l.ID != "a" {
				t.Fatalf("expected first pick a, got %q", l.ID)
			}
			p.Complete(l, OutcomeFailure, 0, tc.kind)

			sa := resolverSnap(t, p, "a")
			if sa.State != string(StateQuarantined) {
				t.Fatalf("A state = %q, want quarantined", sa.State)
			}
			if sa.CooldownRemainingMs != 1000 {
				t.Fatalf("cooldown = %dms, want 1000ms", sa.CooldownRemainingMs)
			}
			if tc.kind == FailureRefused && sa.Refused != 1 {
				t.Fatalf("refused counter = %d, want 1", sa.Refused)
			}
			if tc.kind == FailureServfail && sa.Servfail != 1 {
				t.Fatalf("servfail counter = %d, want 1", sa.Servfail)
			}

			// Quarantined resolver is excluded from normal dispatch.
			for i := 0; i < 3; i++ {
				n := mustAcquire(t, p, "")
				if n.ID != "b" {
					t.Fatalf("dispatch %d picked quarantined resolver %q", i, n.ID)
				}
				p.Complete(n, OutcomeCancel, 0, "")
			}

			// Still quarantined 999ms later.
			clock.Advance(999 * time.Millisecond)
			n := mustAcquire(t, p, "")
			if n.ID != "b" || n.Probe {
				t.Fatalf("before expiry got %q probe=%v, want b", n.ID, n.Probe)
			}
			p.Complete(n, OutcomeCancel, 0, "")

			// Cooldown elapsed: the next acquire leases a half-open probe.
			clock.Advance(2 * time.Millisecond)
			probe := mustAcquire(t, p, "")
			if probe.ID != "a" || !probe.Probe {
				t.Fatalf("after expiry got %q probe=%v, want probing lease on a", probe.ID, probe.Probe)
			}
			if got := resolverSnap(t, p, "a").State; got != string(StateProbing) {
				t.Fatalf("A state during probe = %q, want probing", got)
			}

			// Single-probe guarantee: while A is probing it cannot be leased again.
			other := mustAcquire(t, p, "")
			if other.ID != "b" || other.Probe {
				t.Fatalf("concurrent lease during probe = %q probe=%v, want b", other.ID, other.Probe)
			}
			p.Complete(other, OutcomeCancel, 0, "")

			// Probe success restores the resolver to Healthy with a cleared streak.
			p.Complete(probe, OutcomeSuccess, 30*time.Millisecond, "")
			sa = resolverSnap(t, p, "a")
			if sa.State != string(StateHealthy) {
				t.Fatalf("A state after probe success = %q, want healthy", sa.State)
			}
			if sa.FailStreak != 0 || sa.QuarantineUntilMs != 0 {
				t.Fatalf("A after recovery: failStreak=%d quarantineUntil=%d", sa.FailStreak, sa.QuarantineUntilMs)
			}
			if sa.Successes != 1 {
				t.Fatalf("A successes = %d, want 1", sa.Successes)
			}

			// And it is eligible for normal traffic again.
			again := mustAcquire(t, p, "")
			if again.ID != "a" || again.Probe {
				t.Fatalf("after recovery picked %q probe=%v, want normal a", again.ID, again.Probe)
			}
			p.Complete(again, OutcomeCancel, 0, "")
		})
	}
}

func TestFailedHalfOpenProbeDoublesBackoff(t *testing.T) {
	s := testSettings()
	s.BackoffBaseMs = 1000
	s.BackoffMaxMs = 60000
	p, clock := newTestPool(t, s, twoResolvers())

	l := mustAcquire(t, p, "")
	p.Complete(l, OutcomeFailure, 0, FailureRefused) // failStreak=1 -> 1000ms

	// Nothing is quarantined at expiry other than A; skip straight to the probe.
	clock.Advance(time.Second)
	probe := mustAcquire(t, p, "")
	if !probe.Probe || probe.ID != "a" {
		t.Fatalf("expected probe lease on a, got %+v", probe)
	}
	p.Complete(probe, OutcomeFailure, 0, FailureTimeout) // failed probe -> failStreak=2 -> 2000ms
	sa := resolverSnap(t, p, "a")
	if sa.State != string(StateQuarantined) {
		t.Fatalf("state after failed probe = %q, want quarantined", sa.State)
	}
	if sa.CooldownRemainingMs != 2000 {
		t.Fatalf("cooldown after failed probe = %dms, want 2000ms", sa.CooldownRemainingMs)
	}

	// Second failed probe doubles again.
	clock.Advance(2 * time.Second)
	probe2 := mustAcquire(t, p, "")
	if !probe2.Probe || probe2.ID != "a" {
		t.Fatalf("expected second probe lease on a, got %+v", probe2)
	}
	p.Complete(probe2, OutcomeFailure, 0, FailureServfail) // failStreak=3 -> 4000ms
	if got := resolverSnap(t, p, "a").CooldownRemainingMs; got != 4000 {
		t.Fatalf("cooldown after second failed probe = %dms, want 4000ms", got)
	}
}

func TestTimeoutStreakQuarantine(t *testing.T) {
	s := testSettings()
	s.TimeoutThreshold = 2
	s.BackoffBaseMs = 1000
	p, clock := newTestPool(t, s, twoResolvers())

	p.RecordFailure("a", FailureTimeout)
	sa := resolverSnap(t, p, "a")
	if sa.State != string(StateDegraded) {
		t.Fatalf("state after 1 timeout = %q, want degraded", sa.State)
	}
	if sa.Timeouts != 1 || sa.TimeoutStreak != 1 || sa.CooldownRemainingMs != 0 {
		t.Fatalf("after 1 timeout: %+v", sa)
	}

	p.RecordFailure("a", FailureTimeout)
	sa = resolverSnap(t, p, "a")
	if sa.State != string(StateQuarantined) {
		t.Fatalf("state after 2 timeouts = %q, want quarantined", sa.State)
	}
	if sa.Timeouts != 2 || sa.TimeoutStreak != 2 {
		t.Fatalf("timeout counters: %+v", sa)
	}
	// failStreak=2 -> 2^(2-1) * 1000ms = 2000ms.
	if sa.CooldownRemainingMs != 2000 {
		t.Fatalf("cooldown = %dms, want 2000ms", sa.CooldownRemainingMs)
	}

	// A success resets the streak and returns the resolver to healthy.
	clock.Advance(2 * time.Second)
	probe := mustAcquire(t, p, "")
	if !probe.Probe || probe.ID != "a" {
		t.Fatalf("expected probe on a, got %+v", probe)
	}
	p.Complete(probe, OutcomeSuccess, 20*time.Millisecond, "")
	sa = resolverSnap(t, p, "a")
	if sa.State != string(StateHealthy) || sa.TimeoutStreak != 0 || sa.FailStreak != 0 {
		t.Fatalf("after recovery: %+v", sa)
	}
}

func TestProtocolFailureThresholdAndManualControls(t *testing.T) {
	s := testSettings()
	s.FailureThreshold = 2
	s.BackoffBaseMs = 1000
	p, clock := newTestPool(t, s, twoResolvers())

	p.RecordFailure("a", FailureProtocol)
	if got := resolverSnap(t, p, "a").State; got != string(StateDegraded) {
		t.Fatalf("state after 1 protocol failure = %q, want degraded", got)
	}
	p.RecordFailure("a", FailureProtocol)
	if got := resolverSnap(t, p, "a").State; got != string(StateQuarantined) {
		t.Fatalf("state after 2 protocol failures = %q, want quarantined", got)
	}

	// Manual reset restores health immediately.
	if err := p.ManualReset("a"); err != nil {
		t.Fatal(err)
	}
	sa := resolverSnap(t, p, "a")
	if sa.State != string(StateHealthy) || sa.Failures != 0 || sa.CooldownRemainingMs != 0 {
		t.Fatalf("after manual reset: %+v", sa)
	}

	// Manual quarantine excludes the resolver for the requested duration.
	if err := p.ManualQuarantine("a", 5*time.Second); err != nil {
		t.Fatal(err)
	}
	sa = resolverSnap(t, p, "a")
	if sa.State != string(StateQuarantined) || sa.CooldownRemainingMs != 5000 || sa.LastError != "manual quarantine" {
		t.Fatalf("after manual quarantine: %+v", sa)
	}
	l := mustAcquire(t, p, "")
	if l.ID != "b" {
		t.Fatalf("manual quarantine ignored: picked %q", l.ID)
	}
	p.Complete(l, OutcomeCancel, 0, "")
	clock.Advance(5 * time.Second)
	probe := mustAcquire(t, p, "")
	if !probe.Probe || probe.ID != "a" {
		t.Fatalf("expected probe after manual quarantine expiry, got %+v", probe)
	}
	p.Complete(probe, OutcomeCancel, 0, "") // abandoned probe stays immediately re-probeable
	probe2 := mustAcquire(t, p, "")
	if !probe2.Probe || probe2.ID != "a" {
		t.Fatalf("abandoned probe should be released for retry, got %+v", probe2)
	}
	p.Complete(probe2, OutcomeSuccess, 10*time.Millisecond, "")

	// Stale leases from an older generation must not change health.
	stale := mustAcquire(t, p, "")
	if err := p.ManualQuarantine(stale.ID, time.Minute); err != nil {
		t.Fatal(err)
	}
	before := resolverSnap(t, p, stale.ID)
	p.Complete(stale, OutcomeFailure, 0, FailureRefused)
	after := resolverSnap(t, p, stale.ID)
	if after.State != string(StateQuarantined) || after.Failures != before.Failures ||
		after.Refused != before.Refused || after.CooldownRemainingMs != before.CooldownRemainingMs {
		t.Fatalf("stale lease changed health: before=%+v after=%+v", before, after)
	}

	if err := p.ManualQuarantine("missing", time.Second); err == nil {
		t.Fatal("expected error for unknown resolver")
	}
}

func TestQuarantineJitterBounds(t *testing.T) {
	for _, tc := range []struct {
		name    string
		rng     float64
		wantMin int64
		wantMax int64
	}{
		// Symmetric jitter 0.2 around a 1000ms base: [800ms, 1200ms].
		{"min jitter", 0.0, 800, 800},
		{"no jitter", 0.5, 1000, 1000},
		{"max jitter", 0.999999, 1199, 1200},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s := DefaultSettings()
			s.BackoffBaseMs = 1000
			s.BackoffMaxMs = 60000
			s.BackoffJitter = 0.2
			clock := newFakeClock()
			p, err := New(s, twoResolvers(), WithClock(clock.Now), WithRand(constRand(tc.rng)))
			if err != nil {
				t.Fatal(err)
			}
			defer p.Close()
			p.RecordFailure("a", FailureRefused)
			sa := resolverSnap(t, p, "a")
			if sa.CooldownRemainingMs < tc.wantMin || sa.CooldownRemainingMs > tc.wantMax {
				t.Fatalf("cooldown = %dms, want within [%d, %d]ms", sa.CooldownRemainingMs, tc.wantMin, tc.wantMax)
			}
		})
	}
}

func TestQuarantineBackoffCappedAtMax(t *testing.T) {
	s := testSettings()
	s.BackoffBaseMs = 1000
	s.BackoffMaxMs = 5000
	p, clock := newTestPool(t, s, twoResolvers())
	for i := 0; i < 5; i++ {
		p.RecordFailure("a", FailureRefused)
	}
	sa := resolverSnap(t, p, "a")
	if sa.CooldownRemainingMs != 5000 {
		t.Fatalf("cooldown = %dms, want capped at 5000ms", sa.CooldownRemainingMs)
	}
	clock.Advance(5 * time.Second)
	probe := mustAcquire(t, p, "")
	if !probe.Probe || probe.ID != "a" {
		t.Fatalf("expected probe after capped cooldown, got %+v", probe)
	}
	p.Complete(probe, OutcomeSuccess, 10*time.Millisecond, "")
}

func TestDuplicateTokenBucketPerResolver(t *testing.T) {
	s := testSettings()
	s.Duplication = true
	s.DuplicationQPS = 2
	s.DuplicationBurst = 2
	s.Strategy = StrategyRoundRobin
	p, clock := newTestPool(t, s, twoResolvers())

	p.mu.Lock()
	// Primary is A, so the duplicate candidate is B. Two burst tokens.
	for i := 0; i < 2; i++ {
		l, ok := p.acquireDuplicateLocked("", "a")
		if !ok || l.ID != "b" {
			p.mu.Unlock()
			t.Fatalf("duplicate %d: ok=%v lease=%+v, want b", i, ok, l)
		}
		p.mu.Unlock()
		p.Complete(l, OutcomeCancel, 0, "")
		p.mu.Lock()
	}
	if _, ok := p.acquireDuplicateLocked("", "a"); ok {
		p.mu.Unlock()
		t.Fatal("duplicate granted after burst exhausted")
	}
	// 0.25s at 2 QPS refills 0.5 tokens: still not enough for one query.
	clock.Advance(250 * time.Millisecond)
	if _, ok := p.acquireDuplicateLocked("", "a"); ok {
		p.mu.Unlock()
		t.Fatal("duplicate granted with only 0.5 tokens")
	}
	// Another 0.25s completes one token.
	clock.Advance(250 * time.Millisecond)
	l, ok := p.acquireDuplicateLocked("", "a")
	if !ok || l.ID != "b" {
		p.mu.Unlock()
		t.Fatalf("duplicate after refill: ok=%v lease=%+v", ok, l)
	}
	p.mu.Unlock()
	p.Complete(l, OutcomeCancel, 0, "")

	// A resolver cannot duplicate itself: excluding B yields A instead.
	p.mu.Lock()
	self, ok := p.acquireDuplicateLocked("", "b")
	p.mu.Unlock()
	if !ok || self.ID != "a" {
		t.Fatalf("duplicate excluding b = %+v ok=%v, want a", self, ok)
	}
	p.Complete(self, OutcomeCancel, 0, "")

	// Quarantining B leaves no duplicate candidate for a primary on A.
	p.RecordFailure("b", FailureRefused)
	p.mu.Lock()
	if _, ok := p.acquireDuplicateLocked("", "a"); ok {
		p.mu.Unlock()
		t.Fatal("quarantined resolver was used for duplication")
	}
	p.mu.Unlock()
}

func TestDuplicateTokenBucketNotConsumedWhenDisabled(t *testing.T) {
	s := testSettings()
	s.Duplication = false
	p, _ := newTestPool(t, s, twoResolvers())
	p.mu.Lock()
	if _, ok := p.acquireDuplicateLocked("", "a"); ok {
		p.mu.Unlock()
		t.Fatal("duplicate candidate offered even though helper ignored settings")
	}
	p.mu.Unlock()
}

func TestImportExportRoundTrip(t *testing.T) {
	s := testSettings()
	s.Strategy = StrategyLowestLatency
	s.Duplication = true
	s.DuplicationQPS = 3
	s.DuplicationBurst = 5
	s.Hysteresis = 0.25
	p, clock := newTestPool(t, s, []ResolverConfig{
		{ID: "a", Addr: "192.0.2.1:53", DomainSuffix: "t.example.com", Weight: 2},
		{ID: "b", Addr: "192.0.2.2:53", Weight: 0.5},
	})
	p.RecordSuccess("a", 40*time.Millisecond)
	p.RecordSuccess("a", 60*time.Millisecond)
	p.RecordFailure("b", FailureRefused)

	exported := p.Export()
	raw, err := json.MarshalIndent(exported, "", "  ")
	if err != nil {
		t.Fatal(err)
	}
	// Export must not contain anything other than the documented fields and no
	// in-flight/lease internals.
	if !strings.Contains(string(raw), `"version": 1`) {
		t.Fatalf("export missing version: %s", raw)
	}

	// Restore into a pool with different contents: replace mode.
	q, _ := newTestPool(t, DefaultSettings(), []ResolverConfig{{ID: "old", Addr: "192.0.2.9:53"}})
	if err := q.Import(raw, false); err != nil {
		t.Fatalf("Import(replace): %v", err)
	}
	if got := q.Settings(); got.Strategy != StrategyLowestLatency || !got.Duplication || got.DuplicationQPS != 3 || got.DuplicationBurst != 5 || got.Hysteresis != 0.25 {
		t.Fatalf("imported settings = %+v", got)
	}
	snap := q.Snapshot()
	if len(snap.Resolvers) != 2 || snap.Resolvers[0].ID != "a" || snap.Resolvers[1].ID != "b" {
		t.Fatalf("imported resolvers = %+v", snap.Resolvers)
	}
	sa := resolverSnap(t, q, "a")
	if sa.Addr != "192.0.2.1:53" || sa.DomainSuffix != "t.example.com" || sa.Weight != 2 {
		t.Fatalf("imported resolver config: %+v", sa)
	}
	if sa.Successes != 2 || sa.Failures != 0 || sa.LastRttMs != 60 || sa.EWMARttMs <= 0 {
		t.Fatalf("imported resolver health: %+v", sa)
	}
	sb := resolverSnap(t, q, "b")
	if sb.State != string(StateQuarantined) || sb.Refused != 1 {
		t.Fatalf("imported quarantined resolver: %+v", sb)
	}
	if sb.CooldownRemainingMs <= 0 {
		t.Fatalf("quarantine expiry not preserved: %+v", sb)
	}

	// Merge mode adds/replaces matching IDs and keeps unrelated resolvers.
	r, _ := newTestPool(t, DefaultSettings(), []ResolverConfig{{ID: "keep", Addr: "192.0.2.5:53"}})
	mergeDoc := ExportState{
		Version:  exportVersion,
		Settings: DefaultSettings(),
		Resolvers: []ResolverSnapshot{
			{ID: "a", Addr: "192.0.2.10:53", Weight: 3, State: "healthy"},
			{ID: "new", Addr: "192.0.2.11:53", State: "healthy"},
		},
	}
	mergeRaw, _ := json.Marshal(mergeDoc)
	if err := r.Import(mergeRaw, true); err != nil {
		t.Fatalf("Import(merge): %v", err)
	}
	if got := len(r.Snapshot().Resolvers); got != 3 {
		t.Fatalf("merge resolver count = %d, want 3", got)
	}
	if got := resolverSnap(t, r, "a").Addr; got != "192.0.2.10:53" {
		t.Fatalf("merged resolver a addr = %q", got)
	}
	if got := resolverSnap(t, r, "keep").Addr; got != "192.0.2.5:53" {
		t.Fatalf("unrelated resolver keep lost: %q", got)
	}

	// Expired or probing-at-export quarantine becomes immediately probe-able.
	expiredDoc := ExportState{
		Version:  exportVersion,
		Settings: DefaultSettings(),
		Resolvers: []ResolverSnapshot{
			{ID: "x", Addr: "192.0.2.20:53", State: "probing", FailStreak: 3},
			{ID: "y", Addr: "192.0.2.21:53", State: "quarantined", QuarantineUntilMs: clock.Now().Add(time.Hour).UnixMilli(), FailStreak: 2},
		},
	}
	expRaw, _ := json.Marshal(expiredDoc)
	e, _ := newTestPool(t, DefaultSettings(), []ResolverConfig{{ID: "z", Addr: "192.0.2.30:53"}})
	if err := e.Import(expRaw, false); err != nil {
		t.Fatal(err)
	}
	l := mustAcquire(t, e, "")
	if l.ID != "x" || !l.Probe {
		t.Fatalf("probing-at-export resolver should be probe-eligible, got %+v", l)
	}
	e.Complete(l, OutcomeCancel, 0, "")
	if got := resolverSnap(t, e, "y").State; got != string(StateQuarantined) {
		t.Fatalf("future quarantine state = %q", got)
	}
}

func TestImportRejectsInvalidDocumentsAtomically(t *testing.T) {
	p, _ := newTestPool(t, testSettings(), twoResolvers())
	before := p.Snapshot()

	bad := []string{
		`not json`,
		`{"version":99,"resolvers":[{"id":"a","addr":"192.0.2.1:53"}]}`,
		`{"version":1,"resolvers":[]}`,
		`{"version":1,"resolvers":[{"id":"x","addr":"not-an-ip:53"}]}`,
		`{"version":1,"resolvers":[{"id":"a","addr":"192.0.2.1:53"},{"id":"a","addr":"192.0.2.2:53"}]}`,
		`{"version":1,"settings":{"strategy":"bogus"},"resolvers":[{"id":"x","addr":"192.0.2.5:53"}]}`,
		`{"version":1,"resolvers":[{"id":"x","addr":"192.0.2.5:53"},{"id":"y","addr":"192.0.2.6:53","weight":-1}]}`,
	}
	for i, doc := range bad {
		if err := p.Import([]byte(doc), false); err == nil {
			t.Fatalf("case %d: expected error importing %s", i, doc)
		}
		after := p.Snapshot()
		if len(after.Resolvers) != len(before.Resolvers) {
			t.Fatalf("case %d: failed import mutated resolvers", i)
		}
		for j := range before.Resolvers {
			if before.Resolvers[j].ID != after.Resolvers[j].ID || before.Resolvers[j].Addr != after.Resolvers[j].Addr {
				t.Fatalf("case %d: failed import mutated resolver %d", i, j)
			}
		}
	}
}

func TestResolverCRUDAndSettingsValidation(t *testing.T) {
	p, _ := newTestPool(t, testSettings(), nil)
	if _, err := p.AcquireRoute(""); !errors.Is(err, ErrNoRoute) {
		t.Fatalf("empty pool AcquireRoute error = %v, want ErrNoRoute", err)
	}

	snap, err := p.AddResolver(ResolverConfig{Addr: "192.0.2.1:53"})
	if err != nil {
		t.Fatal(err)
	}
	if snap.ID == "" || snap.Addr != "192.0.2.1:53" {
		t.Fatalf("added resolver: %+v", snap)
	}
	if _, err := p.AddResolver(ResolverConfig{ID: snap.ID, Addr: "192.0.2.2:53"}); err == nil {
		t.Fatal("expected duplicate resolver id to be rejected")
	}
	if _, err := p.AddResolver(ResolverConfig{ID: "host", Addr: "dns.example.com:53"}); err == nil {
		t.Fatal("expected non-literal resolver address to be rejected")
	}

	// Changing the address resets health; changing weight keeps it.
	p.RecordSuccess(snap.ID, 25*time.Millisecond)
	p.RecordFailure("missing", FailureRefused) // no-op
	upd, err := p.UpdateResolver(snap.ID, ResolverConfig{Addr: "192.0.2.1:53", Weight: 4, DomainSuffix: "T.Example.COM."})
	if err != nil {
		t.Fatal(err)
	}
	if upd.Weight != 4 || upd.DomainSuffix != "t.example.com" || upd.Successes != 1 {
		t.Fatalf("weight/suffix update should preserve health: %+v", upd)
	}
	upd, err = p.UpdateResolver(snap.ID, ResolverConfig{Addr: "192.0.2.3:53", Weight: 4, DomainSuffix: "t.example.com"})
	if err != nil {
		t.Fatal(err)
	}
	if upd.Addr != "192.0.2.3:53" || upd.Successes != 0 || upd.EWMARttMs != 200 {
		t.Fatalf("address change should reset metrics: %+v", upd)
	}
	if err := p.RemoveResolver(snap.ID); err != nil {
		t.Fatal(err)
	}
	if err := p.RemoveResolver(snap.ID); err == nil {
		t.Fatal("expected removing unknown resolver to fail")
	}
	if err := p.SetSettings(Settings{Strategy: "nope"}); err == nil {
		t.Fatal("expected invalid settings to be rejected")
	}
}
