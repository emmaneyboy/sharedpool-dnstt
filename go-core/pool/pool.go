package pool

import (
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"math/rand"
	"net"
	"net/netip"
	"strings"
	"sync"
	"time"
	"unicode"
)

var (
	// ErrClosed is returned after Close has been called.
	ErrClosed = errors.New("pool: closed")
	// ErrNoRoute is wrapped by Acquire errors when no resolver can currently
	// serve a query (all are quarantined, probing, or none match the zone).
	ErrNoRoute = errors.New("pool: no available resolver")
)

// Protector marks an underlay socket so that it bypasses the Android VPN.
// The Android VpnService implementation delegates to VpnService.protect(fd).
type Protector interface {
	Protect(fd int) bool
}

type resolver struct {
	id           string
	addr         string
	domainSuffix string
	udpAddr      *net.UDPAddr
	weight       float64

	state           State
	ewma            time.Duration
	lastRTT         time.Duration
	capacity        float64
	successes       uint64
	failures        uint64
	timeouts        uint64
	refused         uint64
	servfail        uint64
	timeoutStreak   int
	failStreak      int
	inflight        int
	quarantineUntil time.Time
	lastError       string
	lastUsed        time.Time
	epoch           uint64
}

type tokenBucket struct {
	tokens float64
	last   time.Time
}

// Lease is a granted route to a resolver. It must be passed back to Complete.
// Unexported fields tie the lease to the resolver generation so stale results
// from before a manual reset/quarantine are ignored.
type Lease struct {
	ID    string
	Zone  string
	Probe bool

	epoch uint64
}

// Pool is the thread-safe shared resolver pool used by every active clone.
type Pool struct {
	mu        sync.Mutex
	settings  Settings
	resolvers map[string]*resolver
	order     []string
	rr        map[string]uint64
	last      map[string]string
	dup       map[string]*tokenBucket
	rng       RandFloat
	clock     Clock
	logf      Logger
	transport *udpTransport
	closed    bool
}

type options struct {
	protector Protector
	clock     Clock
	rng       RandFloat
	logger    Logger
}

// Option customizes a Pool.
type Option func(*options)

// WithProtector installs the Android socket protector.
func WithProtector(p Protector) Option { return func(o *options) { o.protector = p } }

// WithClock injects a fake clock (tests).
func WithClock(c Clock) Option { return func(o *options) { o.clock = c } }

// WithRand injects a deterministic random source in [0, 1) (tests).
func WithRand(r RandFloat) Option { return func(o *options) { o.rng = r } }

// WithLogger installs a diagnostic logger.
func WithLogger(l Logger) Option { return func(o *options) { o.logger = l } }

// New creates a shared resolver pool. An empty resolver list is allowed so the
// Inspector can add resolvers interactively; queries then fail with ErrNoRoute.
func New(settings Settings, resolvers []ResolverConfig, opts ...Option) (*Pool, error) {
	settings = settings.Normalize()
	if err := settings.Validate(); err != nil {
		return nil, err
	}
	o := &options{clock: time.Now, rng: rand.Float64}
	for _, opt := range opts {
		opt(o)
	}
	if o.clock == nil {
		o.clock = time.Now
	}
	if o.rng == nil {
		o.rng = rand.Float64
	}
	p := &Pool{
		settings:  settings,
		resolvers: make(map[string]*resolver),
		rr:        make(map[string]uint64),
		last:      make(map[string]string),
		dup:       make(map[string]*tokenBucket),
		rng:       o.rng,
		clock:     o.clock,
		logf:      o.logger,
		transport: newUDPTransport(o.protector, o.logger),
	}
	for _, cfg := range resolvers {
		r, err := p.buildResolver(cfg, p.resolvers)
		if err != nil {
			return nil, err
		}
		if _, exists := p.resolvers[r.id]; exists {
			return nil, fmt.Errorf("pool: duplicate resolver id %q", r.id)
		}
		p.resolvers[r.id] = r
		p.order = append(p.order, r.id)
	}
	return p, nil
}

func (p *Pool) initialRTT() time.Duration {
	return time.Duration(p.settings.InitialRTTMs * float64(time.Millisecond))
}

func (p *Pool) initialCapacity() float64 {
	return 1000.0 / math.Max(p.settings.InitialRTTMs, 1)
}

// buildResolver validates cfg and returns a resolver with fresh metrics.
// existing is used only to generate a unique ID when cfg.ID is empty.
func (p *Pool) buildResolver(cfg ResolverConfig, existing map[string]*resolver) (*resolver, error) {
	addr := strings.TrimSpace(cfg.Addr)
	ap, err := netip.ParseAddrPort(addr)
	if err != nil || !ap.IsValid() || ap.Port() == 0 || ap.Addr().Zone() != "" {
		return nil, fmt.Errorf("pool: resolver addr %q must be a literal IP:port (IPv6 in brackets)", cfg.Addr)
	}
	ap = netip.AddrPortFrom(ap.Addr().Unmap(), ap.Port())
	canonicalAddr := ap.String()

	suffix := normalizeSuffix(cfg.DomainSuffix)
	if strings.IndexFunc(suffix, unicode.IsSpace) >= 0 || strings.ContainsAny(suffix, "/\\") || len(suffix) > 253 {
		return nil, fmt.Errorf("pool: invalid domain suffix %q", cfg.DomainSuffix)
	}
	weight, err := cfg.normalizedWeight()
	if err != nil {
		return nil, err
	}
	id := strings.TrimSpace(cfg.ID)
	if id == "" {
		id = p.generateIDLocked(canonicalAddr, suffix, existing)
	} else {
		if len(id) > 64 || strings.IndexFunc(id, func(r rune) bool {
			return unicode.IsSpace(r) || unicode.IsControl(r)
		}) >= 0 {
			return nil, fmt.Errorf("pool: invalid resolver id %q", cfg.ID)
		}
	}
	r := &resolver{
		id:           id,
		addr:         canonicalAddr,
		domainSuffix: suffix,
		udpAddr:      net.UDPAddrFromAddrPort(ap),
		weight:       weight,
		state:        StateHealthy,
		ewma:         p.initialRTT(),
		capacity:     p.initialCapacity(),
	}
	return r, nil
}

func (p *Pool) generateIDLocked(addr, suffix string, existing map[string]*resolver) string {
	slug := func(s string) string {
		var b strings.Builder
		for _, r := range strings.ToLower(s) {
			switch {
			case r >= 'a' && r <= 'z', r >= '0' && r <= '9':
				b.WriteRune(r)
			default:
				b.WriteByte('-')
			}
		}
		out := strings.Trim(b.String(), "-")
		for strings.Contains(out, "--") {
			out = strings.ReplaceAll(out, "--", "-")
		}
		if len(out) > 40 {
			out = strings.Trim(out[:40], "-")
		}
		if out == "" {
			out = "resolver"
		}
		return out
	}
	base := "r-" + slug(addr)
	if suffix != "" {
		base += "-" + slug(suffix)
	}
	if _, exists := existing[base]; !exists {
		return base
	}
	for i := 2; ; i++ {
		candidate := fmt.Sprintf("%s-%d", base, i)
		if _, exists := existing[candidate]; !exists {
			return candidate
		}
	}
}

// Settings returns a copy of the active policy.
func (p *Pool) Settings() Settings {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.settings
}

// SetSettings validates and atomically replaces the routing policy.
func (p *Pool) SetSettings(s Settings) error {
	s = s.Normalize()
	if err := s.Validate(); err != nil {
		return err
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.closed {
		return ErrClosed
	}
	old := p.settings
	p.settings = s
	if old.Strategy != s.Strategy || old.Hysteresis != s.Hysteresis {
		p.last = make(map[string]string)
		p.rr = make(map[string]uint64)
	}
	if old.DuplicationQPS != s.DuplicationQPS || old.DuplicationBurst != s.DuplicationBurst || !old.Duplication {
		p.dup = make(map[string]*tokenBucket)
	}
	return nil
}

// AddResolver adds a resolver to the shared pool.
func (p *Pool) AddResolver(cfg ResolverConfig) (ResolverSnapshot, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.closed {
		return ResolverSnapshot{}, ErrClosed
	}
	r, err := p.buildResolver(cfg, p.resolvers)
	if err != nil {
		return ResolverSnapshot{}, err
	}
	if _, exists := p.resolvers[r.id]; exists {
		return ResolverSnapshot{}, fmt.Errorf("pool: resolver id %q already exists", r.id)
	}
	p.resolvers[r.id] = r
	p.order = append(p.order, r.id)
	return p.snapshotLocked(r, p.clock()), nil
}

// UpdateResolver changes a resolver's configuration. Changing its address
// resets health metrics and closes the old UDP socket; changing weight or
// domain suffix keeps health state.
func (p *Pool) UpdateResolver(id string, cfg ResolverConfig) (ResolverSnapshot, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.closed {
		return ResolverSnapshot{}, ErrClosed
	}
	old, ok := p.resolvers[id]
	if !ok {
		return ResolverSnapshot{}, fmt.Errorf("pool: resolver %q not found", id)
	}
	if cfg.ID != "" && strings.TrimSpace(cfg.ID) != id {
		return ResolverSnapshot{}, fmt.Errorf("pool: resolver id cannot be changed")
	}
	cfg.ID = id
	existing := make(map[string]*resolver, len(p.resolvers))
	for k, v := range p.resolvers {
		if k != id {
			existing[k] = v
		}
	}
	nu, err := p.buildResolver(cfg, existing)
	if err != nil {
		return ResolverSnapshot{}, err
	}
	addrChanged := nu.addr != old.addr
	if addrChanged {
		old.addr = nu.addr
		old.udpAddr = nu.udpAddr
		old.epoch++
		p.resetMetricsLocked(old)
		p.transport.dropID(id)
	}
	old.domainSuffix = nu.domainSuffix
	old.weight = nu.weight
	delete(p.dup, id)
	p.last = make(map[string]string)
	return p.snapshotLocked(old, p.clock()), nil
}

// RemoveResolver removes a resolver and closes its UDP socket.
func (p *Pool) RemoveResolver(id string) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.closed {
		return ErrClosed
	}
	if _, ok := p.resolvers[id]; !ok {
		return fmt.Errorf("pool: resolver %q not found", id)
	}
	delete(p.resolvers, id)
	for i, v := range p.order {
		if v == id {
			p.order = append(p.order[:i], p.order[i+1:]...)
			break
		}
	}
	delete(p.dup, id)
	for zone, rid := range p.last {
		if rid == id {
			delete(p.last, zone)
		}
	}
	p.transport.dropID(id)
	return nil
}

func (p *Pool) resetMetricsLocked(r *resolver) {
	r.state = StateHealthy
	r.ewma = p.initialRTT()
	r.lastRTT = 0
	r.capacity = p.initialCapacity()
	r.successes, r.failures, r.timeouts, r.refused = 0, 0, 0, 0
	r.servfail = 0
	r.timeoutStreak, r.failStreak = 0, 0
	r.quarantineUntil = time.Time{}
	r.lastError = ""
	r.lastUsed = time.Time{}
}

// ManualQuarantine excludes a resolver for duration d. Any in-flight result is
// ignored for health purposes.
func (p *Pool) ManualQuarantine(id string, d time.Duration) error {
	if d <= 0 {
		return fmt.Errorf("pool: quarantine duration must be positive")
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.closed {
		return ErrClosed
	}
	r, ok := p.resolvers[id]
	if !ok {
		return fmt.Errorf("pool: resolver %q not found", id)
	}
	now := p.clock()
	r.epoch++
	r.state = StateQuarantined
	r.quarantineUntil = now.Add(d)
	r.lastError = "manual quarantine"
	for zone, rid := range p.last {
		if rid == id {
			delete(p.last, zone)
		}
	}
	return nil
}

// ManualReset clears a resolver's cooldown, error streak and metrics.
func (p *Pool) ManualReset(id string) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.closed {
		return ErrClosed
	}
	r, ok := p.resolvers[id]
	if !ok {
		return fmt.Errorf("pool: resolver %q not found", id)
	}
	r.epoch++
	p.resetMetricsLocked(r)
	delete(p.dup, id)
	for zone, rid := range p.last {
		if rid == id {
			delete(p.last, zone)
		}
	}
	return nil
}

func zoneEligible(suffix, zone string) bool {
	if suffix == "" || zone == "" {
		return true
	}
	return zone == suffix || strings.HasSuffix(zone, "."+suffix)
}

func (p *Pool) candidatesLocked(zone, excludeID string) []*resolver {
	out := make([]*resolver, 0, len(p.order))
	for _, id := range p.order {
		if id == excludeID {
			continue
		}
		r := p.resolvers[id]
		if r == nil || !zoneEligible(r.domainSuffix, zone) {
			continue
		}
		if r.state == StateHealthy || r.state == StateDegraded {
			out = append(out, r)
		}
	}
	return out
}

// AcquireRoute leases the best currently available resolver for zone. If a
// quarantined resolver's cooldown has elapsed, it is leased as a half-open
// probe instead of normal traffic, guaranteeing single-probe recovery.
func (p *Pool) AcquireRoute(zone string) (Lease, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.closed {
		return Lease{}, ErrClosed
	}
	zone = normalizeSuffix(zone)
	now := p.clock()

	// Prefer an expired quarantine as a half-open probe. While Probing, a
	// resolver is excluded from candidatesLocked, so only one probe is allowed.
	for _, id := range p.order {
		r := p.resolvers[id]
		if r == nil || !zoneEligible(r.domainSuffix, zone) {
			continue
		}
		if r.state == StateQuarantined && !r.quarantineUntil.After(now) {
			r.state = StateProbing
			r.inflight++
			r.lastUsed = now
			return Lease{ID: r.id, Zone: zone, Probe: true, epoch: r.epoch}, nil
		}
	}

	r := p.selectLocked(zone, "", true)
	if r == nil {
		return Lease{}, p.noRouteErrorLocked(zone, now)
	}
	r.inflight++
	r.lastUsed = now
	if p.settings.Strategy == StrategyAuto {
		p.last[zone] = r.id
	}
	return Lease{ID: r.id, Zone: zone, epoch: r.epoch}, nil
}

func (p *Pool) noRouteErrorLocked(zone string, now time.Time) error {
	var minWait time.Duration
	eligible := 0
	quarantined := 0
	probing := 0
	for _, id := range p.order {
		r := p.resolvers[id]
		if r == nil || !zoneEligible(r.domainSuffix, zone) {
			continue
		}
		eligible++
		switch r.state {
		case StateQuarantined:
			quarantined++
			wait := r.quarantineUntil.Sub(now)
			if wait < 0 {
				wait = 0
			}
			if minWait == 0 || wait < minWait {
				minWait = wait
			}
		case StateProbing:
			probing++
		}
	}
	switch {
	case eligible == 0:
		if zone != "" {
			return fmt.Errorf("%w: no resolvers configured for zone %q", ErrNoRoute, zone)
		}
		return fmt.Errorf("%w: no resolvers configured", ErrNoRoute)
	case quarantined > 0:
		return fmt.Errorf("%w: %d of %d resolvers quarantined, next probe in %s", ErrNoRoute, quarantined, eligible, minWait.Round(time.Millisecond))
	case probing > 0:
		return fmt.Errorf("%w: %d resolver(s) are being probed", ErrNoRoute, probing)
	default:
		return fmt.Errorf("%w: no healthy resolver available", ErrNoRoute)
	}
}

func (p *Pool) errorPenalty(r *resolver) float64 {
	return 1 + 0.20*float64(r.failStreak) + 0.10*float64(r.timeoutStreak)
}

// scoreLocked returns the lower-is-better Auto score.
func (p *Pool) scoreLocked(r *resolver) float64 {
	rttMs := math.Max(float64(r.ewma)/float64(time.Millisecond), 1)
	capacity := math.Max(r.capacity, 0.01)
	weight := math.Max(r.weight, 0.01)
	return (rttMs / capacity) * p.errorPenalty(r) * (1 + 0.02*float64(r.inflight)) / weight
}

func (p *Pool) rng01Locked() float64 {
	v := p.rng()
	if math.IsNaN(v) || v < 0 {
		return 0
	}
	if v >= 1 {
		return math.Nextafter(1, 0)
	}
	return v
}

func (p *Pool) weightedPickLocked(cands []*resolver) *resolver {
	if len(cands) == 0 {
		return nil
	}
	total := 0.0
	weights := make([]float64, len(cands))
	for i, r := range cands {
		w := math.Max(r.weight, 0.01) / (1 + 0.25*float64(r.failStreak))
		weights[i] = w
		total += w
	}
	if total <= 0 {
		return cands[0]
	}
	target := p.rng01Locked() * total
	acc := 0.0
	for i, w := range weights {
		acc += w
		if target < acc {
			return cands[i]
		}
	}
	return cands[len(cands)-1]
}

// selectLocked chooses among Healthy/Degraded candidates. When primary is
// false (query duplication), Auto affinity is not consulted or changed.
func (p *Pool) selectLocked(zone, excludeID string, primary bool) *resolver {
	cands := p.candidatesLocked(zone, excludeID)
	if len(cands) == 0 {
		return nil
	}
	switch p.settings.Strategy {
	case StrategyLowestLatency:
		best := cands[0]
		for _, r := range cands[1:] {
			if r.ewma < best.ewma || (r.ewma == best.ewma && r.capacity > best.capacity) {
				best = r
			}
		}
		return best
	case StrategyWeighted:
		return p.weightedPickLocked(cands)
	case StrategyRoundRobin:
		idx := p.rr[zone] % uint64(len(cands))
		p.rr[zone]++
		return cands[idx]
	default: // StrategyAuto
		best := cands[0]
		bestScore := p.scoreLocked(best)
		byID := make(map[string]*resolver, len(cands))
		for _, r := range cands {
			byID[r.id] = r
			if s := p.scoreLocked(r); s < bestScore {
				best, bestScore = r, s
			}
		}
		if primary {
			if lastID, ok := p.last[zone]; ok {
				if cur := byID[lastID]; cur != nil {
					curScore := p.scoreLocked(cur)
					// Keep the current route when it is within the hysteresis band.
					if curScore <= bestScore*(1+p.settings.Hysteresis) {
						return cur
					}
				}
			}
		}
		return best
	}
}

// refillDuplicateLocked refills id's duplicate token bucket to now and returns it.
func (p *Pool) refillDuplicateLocked(id string, now time.Time) *tokenBucket {
	b := p.dup[id]
	if b == nil {
		b = &tokenBucket{tokens: float64(p.settings.DuplicationBurst), last: now}
		p.dup[id] = b
		return b
	}
	if now.After(b.last) {
		b.tokens = math.Min(float64(p.settings.DuplicationBurst), b.tokens+now.Sub(b.last).Seconds()*p.settings.DuplicationQPS)
		b.last = now
	}
	return b
}

// acquireDuplicateLocked selects a non-primary resolver that still has
// duplicate budget in its per-resolver token bucket and consumes one token.
func (p *Pool) acquireDuplicateLocked(zone, excludeID string) (Lease, bool) {
	if !p.settings.Duplication {
		return Lease{}, false
	}
	now := p.clock()
	cands := p.candidatesLocked(zone, excludeID)
	if len(cands) == 0 {
		return Lease{}, false
	}
	// First refill every bucket at now, then keep only those with >= 1 token.
	available := make([]*resolver, 0, len(cands))
	for _, r := range cands {
		if p.refillDuplicateLocked(r.id, now).tokens >= 1 {
			available = append(available, r)
		}
	}
	if len(available) == 0 {
		return Lease{}, false
	}
	var chosen *resolver
	switch p.settings.Strategy {
	case StrategyLowestLatency:
		chosen = available[0]
		for _, r := range available[1:] {
			if r.ewma < chosen.ewma || (r.ewma == chosen.ewma && r.capacity > chosen.capacity) {
				chosen = r
			}
		}
	case StrategyWeighted:
		chosen = p.weightedPickLocked(available)
	case StrategyRoundRobin:
		idx := p.rr[zone] % uint64(len(available))
		p.rr[zone]++
		chosen = available[idx]
	default: // Auto: best score, no hysteresis/affinity change
		chosen = available[0]
		best := p.scoreLocked(chosen)
		for _, r := range available[1:] {
			if s := p.scoreLocked(r); s < best {
				chosen, best = r, s
			}
		}
	}
	p.dup[chosen.id].tokens -= 1
	chosen.inflight++
	chosen.lastUsed = now
	return Lease{ID: chosen.id, Zone: zone, epoch: chosen.epoch}, true
}

// Complete reports the outcome of a lease and updates adaptive metrics.
func (p *Pool) Complete(l Lease, outcome Outcome, rtt time.Duration, kind FailureKind) {
	p.mu.Lock()
	defer p.mu.Unlock()
	r := p.resolvers[l.ID]
	if r == nil {
		return
	}
	if r.inflight > 0 {
		r.inflight--
	}
	now := p.clock()
	if l.epoch != r.epoch {
		// Result belongs to a generation that was manually reset/quarantined or
		// whose address changed. Do not let stale information affect health.
		return
	}
	switch outcome {
	case OutcomeCancel:
		if l.Probe && r.state == StateProbing {
			// The probe was abandoned before an answer arrived; release the
			// half-open slot immediately so another query can retry.
			r.state = StateQuarantined
			r.quarantineUntil = now
		}
	case OutcomeSuccess:
		p.recordSuccessLocked(r, rtt, now)
		if p.settings.Strategy == StrategyAuto {
			p.last[l.Zone] = r.id
		}
	case OutcomeFailure:
		p.recordFailureLocked(r, kind, now, l.Probe && r.state == StateProbing)
	}
}

// RecordSuccess feeds an externally observed successful exchange into the
// resolver's metrics. It is used by tests and diagnostics; normal dispatch
// reports through Complete.
func (p *Pool) RecordSuccess(id string, rtt time.Duration) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if r := p.resolvers[id]; r != nil {
		p.recordSuccessLocked(r, rtt, p.clock())
	}
}

// RecordFailure feeds an externally observed failure into the resolver metrics.
func (p *Pool) RecordFailure(id string, kind FailureKind) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if r := p.resolvers[id]; r != nil {
		p.recordFailureLocked(r, kind, p.clock(), r.state == StateProbing)
	}
}

func (p *Pool) recordSuccessLocked(r *resolver, rtt time.Duration, _ time.Time) {
	if rtt < time.Millisecond {
		rtt = time.Millisecond
	}
	if r.successes == 0 {
		r.ewma = rtt
	} else {
		a := p.settings.EWMAAlpha
		r.ewma = time.Duration((1-a)*float64(r.ewma) + a*float64(rtt))
	}
	rttMs := math.Max(float64(rtt)/float64(time.Millisecond), 1)
	observed := 1000.0 / rttMs
	const capAlpha = 0.2
	r.capacity = (1-capAlpha)*r.capacity + capAlpha*observed
	r.capacity = math.Min(math.Max(r.capacity, 0.05), 1000)
	r.successes++
	r.lastRTT = rtt
	r.timeoutStreak = 0
	r.failStreak = 0
	r.state = StateHealthy
	r.quarantineUntil = time.Time{}
	r.lastError = ""
}

func (p *Pool) recordFailureLocked(r *resolver, kind FailureKind, now time.Time, wasProbe bool) {
	switch kind {
	case FailureRefused, FailureServfail, FailureTimeout, FailureProtocol, FailureNetwork:
	default:
		kind = FailureNetwork
	}
	r.failures++
	r.failStreak++
	r.capacity = math.Max(0.05, r.capacity*0.7)
	if kind == FailureTimeout {
		r.timeoutStreak++
		r.timeouts++
		r.lastError = "timeout"
	} else {
		r.timeoutStreak = 0
		switch kind {
		case FailureRefused:
			r.refused++
			r.lastError = "REFUSED"
		case FailureServfail:
			r.servfail++
			r.lastError = "SERVFAIL"
		case FailureProtocol:
			r.lastError = "protocol error"
		default:
			r.lastError = "network error"
		}
	}

	quarantine := wasProbe || kind == FailureRefused || kind == FailureServfail
	if kind == FailureTimeout && r.timeoutStreak >= p.settings.TimeoutThreshold {
		quarantine = true
	}
	if (kind == FailureProtocol || kind == FailureNetwork) && r.failStreak >= p.settings.FailureThreshold {
		quarantine = true
	}
	if quarantine {
		p.quarantineLocked(r, now)
	} else {
		r.state = StateDegraded
		r.quarantineUntil = time.Time{}
	}
}

// quarantineLocked applies exponential backoff with bounded symmetric jitter.
func (p *Pool) quarantineLocked(r *resolver, now time.Time) {
	exp := r.failStreak - 1
	if exp < 0 {
		exp = 0
	}
	if exp > 20 {
		exp = 20
	}
	base := p.settings.BackoffBaseMs
	maxBackoff := p.settings.BackoffMaxMs
	d := float64(base) * math.Pow(2, float64(exp))
	if d > float64(maxBackoff) || math.IsInf(d, 0) || math.IsNaN(d) {
		d = float64(maxBackoff)
	}
	jitter := p.rng01Locked()
	d *= 1 + p.settings.BackoffJitter*(2*jitter-1)
	if d < 100 {
		d = 100
	}
	if d > float64(maxBackoff) {
		d = float64(maxBackoff)
	}
	r.state = StateQuarantined
	r.quarantineUntil = now.Add(time.Duration(d) * time.Millisecond)
}

func (p *Pool) snapshotLocked(r *resolver, now time.Time) ResolverSnapshot {
	s := ResolverSnapshot{
		ID:                r.id,
		Addr:              r.addr,
		DomainSuffix:      r.domainSuffix,
		State:             string(r.state),
		EWMARttMs:         round2(float64(r.ewma) / float64(time.Millisecond)),
		LastRttMs:         round2(float64(r.lastRTT) / float64(time.Millisecond)),
		CapacityQPS:       round2(r.capacity),
		Weight:            r.weight,
		Score:             round4(p.scoreLocked(r)),
		Successes:         r.successes,
		Failures:          r.failures,
		Timeouts:          r.timeouts,
		Refused:           r.refused,
		Servfail:          r.servfail,
		TimeoutStreak:     r.timeoutStreak,
		FailStreak:        r.failStreak,
		InFlight:          r.inflight,
		LastError:         r.lastError,
	}
	if !r.quarantineUntil.IsZero() {
		s.QuarantineUntilMs = r.quarantineUntil.UnixMilli()
		if r.quarantineUntil.After(now) {
			s.CooldownRemainingMs = r.quarantineUntil.Sub(now).Milliseconds()
		}
	}
	if !r.lastUsed.IsZero() {
		s.LastUsedMs = r.lastUsed.UnixMilli()
	}
	return s
}

func round2(v float64) float64 { return math.Round(v*100) / 100 }
func round4(v float64) float64 { return math.Round(v*10000) / 10000 }

// Snapshot returns a point-in-time Inspector view.
func (p *Pool) Snapshot() PoolSnapshot {
	p.mu.Lock()
	defer p.mu.Unlock()
	now := p.clock()
	snap := PoolSnapshot{
		Settings:  p.settings,
		Resolvers: make([]ResolverSnapshot, 0, len(p.order)),
		UpdatedMs: now.UnixMilli(),
	}
	for _, id := range p.order {
		if r := p.resolvers[id]; r != nil {
			snap.Resolvers = append(snap.Resolvers, p.snapshotLocked(r, now))
		}
	}
	return snap
}

// Export produces a portable JSON-marshalable pool document.
func (p *Pool) Export() ExportState {
	p.mu.Lock()
	defer p.mu.Unlock()
	now := p.clock()
	out := ExportState{
		Version:      exportVersion,
		ExportedAtMs: now.UnixMilli(),
		Settings:     p.settings,
		Resolvers:    make([]ResolverSnapshot, 0, len(p.order)),
	}
	for _, id := range p.order {
		if r := p.resolvers[id]; r != nil {
			out.Resolvers = append(out.Resolvers, p.snapshotLocked(r, now))
		}
	}
	return out
}

// Import restores pool state from an Export document. With merge=false the
// existing resolvers and policy are replaced. With merge=true imported
// resolvers are added or replace matching IDs while other resolvers remain.
func (p *Pool) Import(data []byte, merge bool) error {
	raw := struct {
		Version   int                `json:"version"`
		Settings  *Settings          `json:"settings"`
		Resolvers []ResolverSnapshot `json:"resolvers"`
	}{}
	if err := json.Unmarshal(data, &raw); err != nil {
		return fmt.Errorf("pool: invalid import JSON: %w", err)
	}
	if raw.Version > exportVersion {
		return fmt.Errorf("pool: import version %d is newer than supported version %d", raw.Version, exportVersion)
	}
	if len(raw.Resolvers) == 0 {
		return fmt.Errorf("pool: import contains no resolvers")
	}

	p.mu.Lock()
	defer p.mu.Unlock()
	if p.closed {
		return ErrClosed
	}
	now := p.clock()

	settings := p.settings
	if raw.Settings != nil {
		settings = raw.Settings.Normalize()
	} else if !merge {
		settings = DefaultSettings()
	}
	if err := settings.Validate(); err != nil {
		return err
	}

	existing := make(map[string]*resolver, len(p.resolvers)+len(raw.Resolvers))
	if merge {
		for id, r := range p.resolvers {
			existing[id] = r
		}
	}
	built := make([]*resolver, 0, len(raw.Resolvers))
	seenInDoc := make(map[string]struct{}, len(raw.Resolvers))
	for _, snap := range raw.Resolvers {
		cfg := ResolverConfig{ID: snap.ID, Addr: snap.Addr, DomainSuffix: snap.DomainSuffix, Weight: snap.Weight}
		id := strings.TrimSpace(cfg.ID)
		if id != "" {
			if _, dup := seenInDoc[id]; dup {
				return fmt.Errorf("pool: duplicate resolver id %q in import", id)
			}
		}
		r, err := p.buildResolver(cfg, existing)
		if err != nil {
			return err
		}
		seenInDoc[r.id] = struct{}{}
		existing[r.id] = r
		p.applyImportedHealthLocked(r, snap, now)
		built = append(built, r)
	}

	// Validation complete; apply atomically.
	oldStrategy := p.settings.Strategy
	p.settings = settings
	if !merge {
		oldIDs := append([]string(nil), p.order...)
		p.resolvers = make(map[string]*resolver, len(built))
		p.order = p.order[:0]
		for _, r := range built {
			p.resolvers[r.id] = r
			p.order = append(p.order, r.id)
		}
		for _, id := range oldIDs {
			p.transport.dropID(id)
		}
	} else {
		for _, r := range built {
			if old, ok := p.resolvers[r.id]; ok {
				if old.addr != r.addr {
					p.transport.dropID(r.id)
				}
				old.epoch++
				old.addr = r.addr
				old.udpAddr = r.udpAddr
				old.domainSuffix = r.domainSuffix
				old.weight = r.weight
				old.state = r.state
				old.ewma = r.ewma
				old.lastRTT = r.lastRTT
				old.capacity = r.capacity
				old.successes, old.failures, old.timeouts = r.successes, r.failures, r.timeouts
				old.refused, old.servfail = r.refused, r.servfail
				old.timeoutStreak, old.failStreak = r.timeoutStreak, r.failStreak
				old.quarantineUntil = r.quarantineUntil
				old.lastError = r.lastError
				old.lastUsed = r.lastUsed
				// in-flight requests keep counting against the old epoch and will
				// decrement inflight without touching restored health.
			} else {
				p.resolvers[r.id] = r
				p.order = append(p.order, r.id)
			}
		}
	}
	p.last = make(map[string]string)
	p.rr = make(map[string]uint64)
	p.dup = make(map[string]*tokenBucket)
	if oldStrategy != settings.Strategy {
		p.last = make(map[string]string)
	}
	return nil
}

func (p *Pool) applyImportedHealthLocked(r *resolver, s ResolverSnapshot, now time.Time) {
	r.state = StateHealthy
	r.quarantineUntil = time.Time{}
	switch State(strings.ToLower(s.State)) {
	case StateDegraded:
		r.state = StateDegraded
	case StateQuarantined, StateProbing:
		r.state = StateQuarantined
		if s.QuarantineUntilMs > now.UnixMilli() {
			r.quarantineUntil = time.UnixMilli(s.QuarantineUntilMs)
		} else {
			// Expired (or an in-progress probe at export time): immediately eligible
			// for a single half-open probe.
			r.quarantineUntil = now
		}
	}
	if s.EWMARttMs > 0 && !math.IsNaN(s.EWMARttMs) && !math.IsInf(s.EWMARttMs, 0) {
		r.ewma = time.Duration(math.Min(s.EWMARttMs, 60000) * float64(time.Millisecond))
	}
	if s.CapacityQPS > 0 && !math.IsNaN(s.CapacityQPS) && !math.IsInf(s.CapacityQPS, 0) {
		r.capacity = math.Min(math.Max(s.CapacityQPS, 0.05), 1000)
	}
	if s.LastRttMs > 0 && !math.IsNaN(s.LastRttMs) && !math.IsInf(s.LastRttMs, 0) {
		r.lastRTT = time.Duration(math.Min(s.LastRttMs, 60000) * float64(time.Millisecond))
	}
	r.successes = s.Successes
	r.failures = s.Failures
	r.timeouts = s.Timeouts
	r.refused = s.Refused
	r.servfail = s.Servfail
	r.timeoutStreak = maxInt(s.TimeoutStreak, 0)
	r.failStreak = maxInt(s.FailStreak, 0)
	if s.LastUsedMs > 0 {
		r.lastUsed = time.UnixMilli(s.LastUsedMs)
	}
	r.lastError = s.LastError
	if r.state == StateQuarantined && r.failStreak == 0 {
		r.failStreak = 1
	}
}

func maxInt(a, b int) int {
	if a > b {
		return a
	}
	return b
}

// Close closes every resolver UDP socket and rejects further operations.
func (p *Pool) Close() error {
	p.mu.Lock()
	if p.closed {
		p.mu.Unlock()
		return nil
	}
	p.closed = true
	p.mu.Unlock()
	p.transport.closeAll()
	return nil
}

// ResolverHealthForTest returns a compact string summary used only in tests.
func (p *Pool) ResolverHealthForTest(id string) string {
	p.mu.Lock()
	defer p.mu.Unlock()
	r := p.resolvers[id]
	if r == nil {
		return "missing"
	}
	return fmt.Sprintf("%s rtt=%s cap=%.2f fail=%d timeout=%d epoch=%d", r.state, r.ewma, r.capacity, r.failStreak, r.timeoutStreak, r.epoch)
}
