package balancer

import (
	"context"
	"errors"
	"fmt"
	"math"
	"math/rand"
	"net"
	"sort"
	"sync"
	"sync/atomic"
	"time"

	"github.com/sharedpool/dnstt-android/go-core/internal/nettune"
	"github.com/sharedpool/dnstt-android/go-core/socks5"
)

const (
	defaultUpstreamRTT = 120 * time.Millisecond
	upstreamDialBudget = 3 * time.Second
)

// LogFunc receives low-volume balancer diagnostics.
type LogFunc func(level, format string, args ...interface{})

type upstream struct {
	id            string
	addr          string
	ewma          time.Duration
	samples       uint64
	successes     uint64
	failures      uint64
	failStreak    int
	cooldownUntil time.Time
	active        int
	relays        map[*relay]struct{}
}

// Balancer is the local SOCKS5 balancer. It dynamically tracks clone-local
// SOCKS5 upstreams, ranks them by handshake latency and health, hedges requests
// across clones, and detects stalled CONNECT relays.
type Balancer struct {
	cfg  Config
	logf LogFunc

	ctx    context.Context
	cancel context.CancelFunc
	ln     net.Listener

	mu        sync.Mutex
	upstreams map[string]*upstream
	order     []string
	relays    map[*relay]struct{}
	closed    bool
	rr        uint64

	wg           sync.WaitGroup
	txBytes      atomic.Uint64
	rxBytes      atomic.Uint64
	activeRelays atomic.Int64
}

// New binds the loopback listener and starts accepting SOCKS5 clients.
func New(cfg Config, logf LogFunc) (*Balancer, error) {
	cfg = cfg.Normalize()
	if err := cfg.Validate(); err != nil {
		return nil, err
	}
	if logf == nil {
		logf = func(string, string, ...interface{}) {}
	}
	host, port, _ := net.SplitHostPort(cfg.ListenAddr)
	if host == "localhost" {
		host = "127.0.0.1"
	}
	ln, err := net.Listen("tcp", net.JoinHostPort(host, port))
	if err != nil {
		return nil, fmt.Errorf("balancer: listen on %s: %w", cfg.ListenAddr, err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	b := &Balancer{
		cfg:       cfg,
		logf:      logf,
		ctx:       ctx,
		cancel:    cancel,
		ln:        ln,
		upstreams: make(map[string]*upstream),
		relays:    make(map[*relay]struct{}),
	}
	b.wg.Add(1)
	go func() {
		defer b.wg.Done()
		b.acceptLoop()
	}()
	return b, nil
}

// ListenAddr returns the bound loopback address (127.0.0.1:port).
func (b *Balancer) ListenAddr() string { return b.ln.Addr().String() }

// Close stops the listener, closes every active relay and waits for handlers.
func (b *Balancer) Close() {
	b.mu.Lock()
	if b.closed {
		b.mu.Unlock()
		return
	}
	b.closed = true
	relays := make([]*relay, 0, len(b.relays))
	for r := range b.relays {
		relays = append(relays, r)
	}
	b.mu.Unlock()

	b.cancel()
	_ = b.ln.Close()
	for _, r := range relays {
		r.close()
	}
	b.wg.Wait()
}

func (b *Balancer) acceptLoop() {
	for {
		conn, err := b.ln.Accept()
		if err != nil {
			if b.ctx.Err() != nil || errors.Is(err, net.ErrClosed) {
				return
			}
			var ne net.Error
			if errors.As(err, &ne) && ne.Timeout() {
				continue
			}
			b.logf("warn", "balancer: accept failed: %v", err)
			return
		}
		b.wg.Add(1)
		go func() {
			defer b.wg.Done()
			b.serveConn(conn)
		}()
	}
}

// ---- upstream registry ----

// UpsertUpstream registers a clone-local SOCKS5 listener or updates its address
// during a live clone edit. Existing relays keep their old connections.
func (b *Balancer) UpsertUpstream(id, addr string) {
	b.mu.Lock()
	if b.closed {
		b.mu.Unlock()
		return
	}
	if up, ok := b.upstreams[id]; ok {
		if up.addr != addr {
			up.addr = addr
			up.ewma = defaultUpstreamRTT
			up.samples = 0
			up.failStreak = 0
			up.cooldownUntil = time.Time{}
		}
		b.mu.Unlock()
		return
	}
	up := &upstream{
		id:     id,
		addr:   addr,
		ewma:   defaultUpstreamRTT,
		relays: make(map[*relay]struct{}),
	}
	b.upstreams[id] = up
	b.order = append(b.order, id)
	b.mu.Unlock()
	b.logf("info", "balancer: upstream %s registered at %s", id, addr)
}

// RemoveUpstream removes an upstream and closes any relays using it.
func (b *Balancer) RemoveUpstream(id string) {
	b.mu.Lock()
	up := b.upstreams[id]
	if up == nil {
		b.mu.Unlock()
		return
	}
	delete(b.upstreams, id)
	for i, v := range b.order {
		if v == id {
			b.order = append(b.order[:i], b.order[i+1:]...)
			break
		}
	}
	relays := make([]*relay, 0, len(up.relays))
	for r := range up.relays {
		relays = append(relays, r)
	}
	b.mu.Unlock()
	for _, r := range relays {
		r.close()
	}
	b.logf("info", "balancer: upstream %s removed", id)
}

func (b *Balancer) scoreLocked(up *upstream, now time.Time) float64 {
	rttMs := math.Max(float64(up.ewma)/float64(time.Millisecond), 1)
	if up.cooldownUntil.After(now) {
		remaining := float64(up.cooldownUntil.Sub(now)) / float64(time.Millisecond)
		return 1e9 + remaining
	}
	penalty := 1 + 0.25*float64(up.failStreak)
	load := 1 + 0.05*float64(up.active)
	return rttMs * penalty * load
}

// candidates returns up to max upstreams ordered best-first according to the
// configured strategy. Upstreams serving a penalty cooldown are tried only
// after all non-cooled upstreams (and sorted by remaining cooldown), so a fully
// cooled-down set still sees traffic.
func (b *Balancer) candidates(max int) []*upstream {
	b.mu.Lock()
	defer b.mu.Unlock()
	now := time.Now()
	ready := make([]*upstream, 0, len(b.order))
	cooled := make([]*upstream, 0, len(b.order))
	for _, id := range b.order {
		up := b.upstreams[id]
		if up == nil {
			continue
		}
		if up.cooldownUntil.After(now) {
			cooled = append(cooled, up)
		} else {
			ready = append(ready, up)
		}
	}
	switch b.cfg.Strategy {
	case StrategyLowestLatency:
		sort.SliceStable(ready, func(i, j int) bool {
			li, lj := ready[i].ewma, ready[j].ewma
			if ready[i].samples == 0 {
				li = defaultUpstreamRTT
			}
			if ready[j].samples == 0 {
				lj = defaultUpstreamRTT
			}
			if li != lj {
				return li < lj
			}
			return b.scoreLocked(ready[i], now) < b.scoreLocked(ready[j], now)
		})
	case StrategyRoundRobin:
		if len(ready) > 1 {
			off := int(b.rr % uint64(len(ready)))
			b.rr++
			rotated := make([]*upstream, 0, len(ready))
			rotated = append(rotated, ready[off:]...)
			rotated = append(rotated, ready[:off]...)
			ready = rotated
		}
	case StrategyLeastConnections:
		sort.SliceStable(ready, func(i, j int) bool {
			if ready[i].active != ready[j].active {
				return ready[i].active < ready[j].active
			}
			return b.scoreLocked(ready[i], now) < b.scoreLocked(ready[j], now)
		})
	case StrategyRandom:
		rand.Shuffle(len(ready), func(i, j int) { ready[i], ready[j] = ready[j], ready[i] })
	default: // StrategyAuto
		sort.SliceStable(ready, func(i, j int) bool {
			return b.scoreLocked(ready[i], now) < b.scoreLocked(ready[j], now)
		})
	}
	sort.SliceStable(cooled, func(i, j int) bool {
		return cooled[i].cooldownUntil.Before(cooled[j].cooldownUntil)
	})
	list := append(ready, cooled...)
	if len(list) > max {
		list = list[:max]
	}
	return list
}

// tuneTCP applies the configured TCP socket tuning to a balancer connection.
func (b *Balancer) tuneTCP(conn net.Conn) {
	opts := nettune.DefaultOptions()
	if b.cfg.TCPNoDelay != nil {
		opts.NoDelay = *b.cfg.TCPNoDelay
	}
	if b.cfg.SendBufferBytes > 0 {
		opts.SendBuffer = b.cfg.SendBufferBytes
	}
	if b.cfg.RecvBufferBytes > 0 {
		opts.RecvBuffer = b.cfg.RecvBufferBytes
	}
	nettune.TuneTCP(conn, opts)
}

func (b *Balancer) recordSuccess(up *upstream, latency time.Duration) {
	if latency < time.Millisecond {
		latency = time.Millisecond
	}
	b.mu.Lock()
	if b.upstreams[up.id] != up {
		b.mu.Unlock()
		return
	}
	if up.samples == 0 {
		up.ewma = latency
	} else {
		// Handshake latency includes scheduling noise on mobile; alpha 0.3 reacts
		// quickly to a clone that becomes slow (e.g. its SSH server is congested).
		up.ewma = time.Duration(0.7*float64(up.ewma) + 0.3*float64(latency))
	}
	up.samples++
	up.successes++
	up.failStreak = 0
	up.cooldownUntil = time.Time{}
	b.mu.Unlock()
}

func (b *Balancer) recordFailure(up *upstream, reason string) {
	b.mu.Lock()
	if b.upstreams[up.id] != up {
		b.mu.Unlock()
		return
	}
	up.failures++
	up.failStreak++
	var cooldown time.Duration
	if up.failStreak >= 2 {
		exp := up.failStreak - 2
		if exp > 10 {
			exp = 10
		}
		ms := float64(b.cfg.CooldownBaseMs) * math.Pow(2, float64(exp))
		if ms > float64(b.cfg.CooldownMaxMs) {
			ms = float64(b.cfg.CooldownMaxMs)
		}
		cooldown = time.Duration(ms) * time.Millisecond
		up.cooldownUntil = time.Now().Add(cooldown)
	}
	upId := up.id
	b.mu.Unlock()
	if cooldown > 0 {
		b.logf("warn", "balancer: upstream %s failure (%s); cooldown %s", upId, reason, cooldown.Round(time.Millisecond))
	} else {
		b.logf("debug", "balancer: upstream %s failure (%s)", upId, reason)
	}
}

// ---- request handling ----

func (b *Balancer) serveConn(conn net.Conn) {
	defer conn.Close()
	b.tuneTCP(conn)
	_ = conn.SetDeadline(time.Now().Add(20 * time.Second))
	if err := socks5.ServerHandshake(conn); err != nil {
		return
	}
	req, err := socks5.ReadRequest(conn)
	if err != nil {
		_ = socks5.WriteReplyCode(conn, socks5.RepGeneralFailure)
		return
	}
	if req.Cmd != socks5.CmdConnect && req.Cmd != socks5.CmdUDPInTCP {
		_ = socks5.WriteReplyCode(conn, socks5.RepCommandNotSupported)
		return
	}
	upConn, up, _, rep := b.openUpstream(req)
	if upConn == nil {
		_ = socks5.WriteReplyCode(conn, rep)
		return
	}
	_ = conn.SetDeadline(time.Time{})
	_ = upConn.SetDeadline(time.Time{})
	// Always send a canonical reply to the client instead of proxying arbitrary
	// upstream BND.ADDR values.
	if err := socks5.WriteReply(conn, socks5.RepSuccess, socks5.Addr{Atyp: socks5.AtypIPv4, Host: "0.0.0.0"}); err != nil {
		_ = upConn.Close()
		return
	}
	r := &relay{
		b:        b,
		up:       up,
		down:     conn,
		upstream: upConn,
		mode:     req.Cmd,
	}
	if !b.registerRelay(r, up) {
		r.close()
		return
	}
	defer b.unregisterRelay(r, up)
	r.run()
}

type attemptResult struct {
	up           *upstream
	conn         net.Conn
	bind         socks5.Addr
	rep          byte
	latency      time.Duration
	transportErr error
}

// openUpstream races up to MaxAttempts upstreams. The primary is started first;
// if it has not produced a SOCKS reply within HedgeDelayMs the next upstream is
// started concurrently. The first successful upstream wins, all other attempts
// are cancelled, and the client never waits for a dead clone beyond the hedge.
func (b *Balancer) openUpstream(req socks5.Request) (net.Conn, *upstream, socks5.Addr, byte) {
	cands := b.candidates(b.cfg.MaxAttempts)
	if len(cands) == 0 {
		return nil, nil, socks5.Addr{}, socks5.RepGeneralFailure
	}
	dialTimeout := time.Duration(b.cfg.DialTimeoutMs) * time.Millisecond
	hedgeDelay := time.Duration(b.cfg.HedgeDelayMs) * time.Millisecond
	ctx, cancel := context.WithTimeout(b.ctx, dialTimeout)
	defer cancel()

	results := make(chan attemptResult, len(cands))
	launched, pending := 0, 0
	launch := func() {
		up := cands[launched]
		launched++
		pending++
		go b.tryUpstream(ctx, up, req, results)
	}
	launch()

	hedge := time.NewTimer(hedgeDelay)
	defer hedge.Stop()
	total := time.NewTimer(dialTimeout)
	defer total.Stop()

	lastRep := byte(socks5.RepGeneralFailure)
	drain := func() {
		limit := time.NewTimer(2 * time.Second)
		defer limit.Stop()
		for pending > 0 {
			select {
			case res := <-results:
				pending--
				if res.conn != nil {
					_ = res.conn.Close()
				}
			case <-limit.C:
				pending = 0
			}
		}
	}

	for pending > 0 {
		select {
		case res := <-results:
			pending--
			if res.conn != nil {
				cancel()
				drain()
				b.recordSuccess(res.up, res.latency)
				return res.conn, res.up, res.bind, socks5.RepSuccess
			}
			if res.transportErr != nil {
				b.recordFailure(res.up, res.transportErr.Error())
			} else if res.rep != socks5.RepSuccess {
				// A SOCKS error reply means the clone is reachable but the
				// destination failed; do not put the clone into cooldown.
				lastRep = res.rep
			}
			if pending == 0 && launched < len(cands) {
				if !hedge.Stop() {
					select {
					case <-hedge.C:
					default:
					}
				}
				hedge.Reset(hedgeDelay)
				launch()
			}
		case <-hedge.C:
			if launched < len(cands) && pending > 0 {
				launch()
				hedge.Reset(hedgeDelay)
			}
		case <-total.C:
			cancel()
			drain()
			if lastRep == socks5.RepSuccess {
				lastRep = socks5.RepGeneralFailure
			}
			return nil, nil, socks5.Addr{}, lastRep
		}
	}
	if lastRep == socks5.RepSuccess {
		lastRep = socks5.RepGeneralFailure
	}
	return nil, nil, socks5.Addr{}, lastRep
}

func (b *Balancer) tryUpstream(ctx context.Context, up *upstream, req socks5.Request, out chan<- attemptResult) {
	res := attemptResult{up: up, rep: socks5.RepGeneralFailure}
	// Read the address under the registry lock: a live clone reconfigure may
	// update it concurrently.
	b.mu.Lock()
	upAddr := up.addr
	b.mu.Unlock()
	d := net.Dialer{Timeout: upstreamDialBudget}
	dctx, dcancel := context.WithTimeout(ctx, upstreamDialBudget)
	raw, err := d.DialContext(dctx, "tcp", upAddr)
	dcancel()
	if err != nil {
		res.transportErr = fmt.Errorf("upstream %s dial: %w", up.id, err)
		out <- res
		return
	}
	conn := raw
	b.tuneTCP(conn)
	if deadline, ok := ctx.Deadline(); ok {
		_ = conn.SetDeadline(deadline)
	} else {
		_ = conn.SetDeadline(time.Now().Add(time.Duration(b.cfg.DialTimeoutMs) * time.Millisecond))
	}
	// handedOff is closed once the connection is about to be returned to the
	// caller. The watcher only aborts in-flight attempts: after a hand-off the
	// caller owns the connection and cancelling ctx (which happens as soon as
	// any attempt wins) must not close it.
	handedOff := make(chan struct{})
	var stopOnce sync.Once
	handOff := func() { stopOnce.Do(func() { close(handedOff) }) }
	go func() {
		select {
		case <-ctx.Done():
			select {
			case <-handedOff:
				return
			default:
				_ = conn.Close()
			}
		case <-handedOff:
		}
	}()
	defer handOff()

	fail := func(err error) {
		_ = conn.Close()
		res.transportErr = err
		out <- res
	}
	if err := socks5.ClientHandshake(conn); err != nil {
		fail(fmt.Errorf("upstream %s handshake: %w", up.id, err))
		return
	}
	start := time.Now()
	if err := socks5.WriteRequest(conn, req.Cmd, req.Dest); err != nil {
		fail(fmt.Errorf("upstream %s request write: %w", up.id, err))
		return
	}
	rep, bind, err := socks5.ReadReply(conn)
	res.latency = time.Since(start)
	if err != nil {
		fail(fmt.Errorf("upstream %s reply: %w", up.id, err))
		return
	}
	if rep != socks5.RepSuccess {
		_ = conn.Close()
		res.rep = rep
		out <- res
		return
	}
	// Detach the cancellation watcher before publishing the winner. The result
	// is always sent (the channel is buffered for every candidate); if another
	// attempt has already won, openUpstream's drain closes this connection.
	handOff()
	res.conn = conn
	res.bind = bind
	res.rep = socks5.RepSuccess
	out <- res
}

// ---- relay bookkeeping ----

func (b *Balancer) registerRelay(r *relay, up *upstream) bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.closed || b.upstreams[up.id] != up {
		return false
	}
	b.relays[r] = struct{}{}
	up.relays[r] = struct{}{}
	up.active++
	b.activeRelays.Add(1)
	return true
}

func (b *Balancer) unregisterRelay(r *relay, up *upstream) {
	b.mu.Lock()
	if _, ok := b.relays[r]; ok {
		delete(b.relays, r)
		b.activeRelays.Add(-1)
	}
	delete(up.relays, r)
	if up.active > 0 {
		up.active--
	}
	b.mu.Unlock()
}

func (b *Balancer) addTx(n int64) { b.txBytes.Add(uint64(n)) }
func (b *Balancer) addRx(n int64) { b.rxBytes.Add(uint64(n)) }

// UpstreamStat is the telemetry view of one clone upstream.
type UpstreamStat struct {
	ID                  string  `json:"id"`
	Addr                string  `json:"addr"`
	EWMAHandshakeMs     float64 `json:"ewmaHandshakeMs"`
	Successes           uint64  `json:"successes"`
	Failures            uint64  `json:"failures"`
	FailStreak          int     `json:"failStreak"`
	CooldownRemainingMs int64   `json:"cooldownRemainingMs"`
	ActiveRelays        int     `json:"activeRelays"`
	Score               float64 `json:"score"`
}

// Stats is the telemetry view of the balancer.
type Stats struct {
	ListenAddr   string         `json:"listenAddr"`
	TxBytes      uint64         `json:"txBytes"`
	RxBytes      uint64         `json:"rxBytes"`
	ActiveRelays int64          `json:"activeRelays"`
	Upstreams    []UpstreamStat `json:"upstreams"`
	UpdatedMs    int64          `json:"updatedMs"`
}

// Stats returns a point-in-time snapshot for the dashboard.
func (b *Balancer) Stats() Stats {
	b.mu.Lock()
	defer b.mu.Unlock()
	now := time.Now()
	st := Stats{
		ListenAddr:   b.ListenAddr(),
		TxBytes:      b.txBytes.Load(),
		RxBytes:      b.rxBytes.Load(),
		ActiveRelays: b.activeRelays.Load(),
		Upstreams:    make([]UpstreamStat, 0, len(b.order)),
		UpdatedMs:    now.UnixMilli(),
	}
	for _, id := range b.order {
		up := b.upstreams[id]
		if up == nil {
			continue
		}
		us := UpstreamStat{
			ID:              up.id,
			Addr:            up.addr,
			EWMAHandshakeMs: math.Round(float64(up.ewma)/float64(time.Millisecond)*100) / 100,
			Successes:       up.successes,
			Failures:        up.failures,
			FailStreak:      up.failStreak,
			ActiveRelays:    up.active,
			Score:           math.Round(b.scoreLocked(up, now)*100) / 100,
		}
		if up.cooldownUntil.After(now) {
			us.CooldownRemainingMs = up.cooldownUntil.Sub(now).Milliseconds()
		}
		st.Upstreams = append(st.Upstreams, us)
	}
	return st
}
