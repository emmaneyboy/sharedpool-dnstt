package pool

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"net"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// testDNSServer is a minimal UDP DNS responder for transport tests. The
// handler receives a copy of the query and returns the raw response, or nil to
// silently drop the query (simulating a dead resolver / middlebox drop).
type testDNSServer struct {
	conn    *net.UDPConn
	queries atomic.Int64
	wg      sync.WaitGroup
}

func startDNSServer(t *testing.T, handler func(req []byte) []byte) *testDNSServer {
	t.Helper()
	conn, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("listen udp: %v", err)
	}
	s := &testDNSServer{conn: conn}
	s.wg.Add(1)
	go func() {
		defer s.wg.Done()
		buf := make([]byte, 4096)
		for {
			n, addr, err := conn.ReadFromUDP(buf)
			if err != nil {
				return
			}
			s.queries.Add(1)
			req := make([]byte, n)
			copy(req, buf[:n])
			resp := handler(req)
			if resp == nil {
				continue
			}
			_, _ = conn.WriteToUDP(resp, addr)
		}
	}()
	t.Cleanup(func() {
		_ = conn.Close()
		s.wg.Wait()
	})
	return s
}

func (s *testDNSServer) addr() string { return s.conn.LocalAddr().String() }

func dnsResponse(req []byte, rcode byte) []byte {
	resp := make([]byte, len(req))
	copy(resp, req)
	resp[2] = 0x81 // QR=1, RD=1
	resp[3] = 0x80 | (rcode & 0x0f)
	return resp
}

func dnsQuery(tag uint32) []byte {
	q := make([]byte, 20)
	binary.BigEndian.PutUint16(q[0:2], uint16(tag&0xffff))
	q[2] = 0x01 // RD
	binary.BigEndian.PutUint16(q[4:6], 1)
	binary.BigEndian.PutUint16(q[12:14], 2)
	copy(q[14:], "tx")
	binary.BigEndian.PutUint16(q[16:18], 16) // TXT
	binary.BigEndian.PutUint16(q[18:20], 1)  // IN
	return q
}

func waitFor(t *testing.T, timeout time.Duration, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatal("condition not met before timeout")
}

// TestExchangeSharedSocketConcurrent hammers one shared Pool from many
// goroutines at once. It is meaningful under `go test -race`: it exercises
// concurrent transaction-ID demultiplexing on the per-resolver UDP socket, pool
// locking and live snapshotting while queries are in flight.
func TestExchangeSharedSocketConcurrent(t *testing.T) {
	s1 := startDNSServer(t, func(req []byte) []byte {
		return dnsResponse(req, 0)
	})
	s2 := startDNSServer(t, func(req []byte) []byte {
		return dnsResponse(req, 0)
	})

	s := DefaultSettings()
	s.Strategy = StrategyRoundRobin
	s.QueryTimeoutMs = 2000
	clock := newFakeClock()
	p, err := New(s, []ResolverConfig{
		{ID: "r1", Addr: s1.addr()},
		{ID: "r2", Addr: s2.addr()},
	}, WithClock(clock.Now), WithRand(constRand(0.5)))
	if err != nil {
		t.Fatal(err)
	}
	defer p.Close()

	const clones = 16
	const perClone = 25
	var wg sync.WaitGroup
	errs := make(chan error, clones*perClone)
	stop := make(chan struct{})

	// Concurrent snapshot readers mimic the Android Inspector polling while
	// clones are dispatching through the shared pool.
	var readers sync.WaitGroup
	for i := 0; i < 4; i++ {
		readers.Add(1)
		go func() {
			defer readers.Done()
			for {
				select {
				case <-stop:
					return
				default:
					snap := p.Snapshot()
					if len(snap.Resolvers) != 2 {
						errs <- fmt.Errorf("snapshot resolver count = %d", len(snap.Resolvers))
						return
					}
					_ = p.Settings()
				}
			}
		}()
	}

	for c := 0; c < clones; c++ {
		wg.Add(1)
		go func(clone int) {
			defer wg.Done()
			for i := 0; i < perClone; i++ {
				ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
				res, err := p.Exchange(ctx, dnsQuery(uint32(clone*1000+i)), ExchangeOptions{Zone: "t.example.com"})
				cancel()
				if err != nil {
					errs <- fmt.Errorf("clone %d query %d: %w", clone, i, err)
					return
				}
				if res.ResolverID != "r1" && res.ResolverID != "r2" {
					errs <- fmt.Errorf("unexpected resolver %q", res.ResolverID)
					return
				}
				if len(res.Response) < 12 || res.Response[2]&0x80 == 0 {
					errs <- fmt.Errorf("malformed response")
					return
				}
				// Original transaction ID must be restored on the returned copy.
				if got, want := binary.BigEndian.Uint16(res.Response[:2]), uint16((clone*1000+i)&0xffff); got != want {
					errs <- fmt.Errorf("txid = %d, want %d", got, want)
					return
				}
			}
		}(c)
	}
	wg.Wait()
	close(stop)
	readers.Wait()
	close(errs)
	for err := range errs {
		t.Fatal(err)
	}

	total := clones * perClone
	if got := s1.queries.Load() + s2.queries.Load(); got != int64(total) {
		t.Fatalf("server query count = %d, want %d", got, total)
	}
	if s1.queries.Load() == 0 || s2.queries.Load() == 0 {
		t.Fatalf("round robin did not use both resolvers: r1=%d r2=%d", s1.queries.Load(), s2.queries.Load())
	}
	sa := resolverSnap(t, p, "r1")
	sb := resolverSnap(t, p, "r2")
	if int(sa.Successes+sb.Successes) != total {
		t.Fatalf("success counters = %d, want %d", sa.Successes+sb.Successes, total)
	}
	for _, r := range []ResolverSnapshot{sa, sb} {
		if r.State != string(StateHealthy) || r.Failures != 0 || r.Timeouts != 0 || r.InFlight != 0 {
			t.Fatalf("healthy resolver after concurrent run has unexpected metrics: %+v", r)
		}
	}
}

func TestExchangeRefusedQuarantinesAndFailsOver(t *testing.T) {
	refusing := startDNSServer(t, func(req []byte) []byte {
		return dnsResponse(req, rcodeRefused)
	})
	healthy := startDNSServer(t, func(req []byte) []byte {
		return dnsResponse(req, 0)
	})
	s := DefaultSettings()
	s.Strategy = StrategyAuto
	s.QueryTimeoutMs = 1000
	p, err := New(s, []ResolverConfig{
		{ID: "bad", Addr: refusing.addr()},
		{ID: "good", Addr: healthy.addr()},
	}, WithClock(newFakeClock().Now), WithRand(constRand(0.5)))
	if err != nil {
		t.Fatal(err)
	}
	defer p.Close()

	ctx := context.Background()
	if _, err := p.Exchange(ctx, dnsQuery(1), ExchangeOptions{Zone: "t.example.com"}); err == nil {
		t.Fatal("expected REFUSED exchange to fail")
	}
	bad := resolverSnap(t, p, "bad")
	if bad.State != string(StateQuarantined) || bad.Refused != 1 {
		t.Fatalf("REFUSED resolver snapshot = %+v", bad)
	}

	// The next logical query is routed around the quarantined resolver.
	res, err := p.Exchange(ctx, dnsQuery(2), ExchangeOptions{Zone: "t.example.com"})
	if err != nil {
		t.Fatalf("failover exchange: %v", err)
	}
	if res.ResolverID != "good" {
		t.Fatalf("failover used %q, want good", res.ResolverID)
	}
	if got := resolverSnap(t, p, "bad").InFlight; got != 0 {
		t.Fatalf("quarantined resolver inflight = %d, want 0", got)
	}
}

func TestExchangeServfailAndTimeoutQuarantine(t *testing.T) {
	dead := startDNSServer(t, func([]byte) []byte { return nil })
	servfail := startDNSServer(t, func(req []byte) []byte {
		return dnsResponse(req, rcodeServfail)
	})
	s := DefaultSettings()
	s.Strategy = StrategyAuto
	s.QueryTimeoutMs = 120
	s.TimeoutThreshold = 1
	s.BackoffBaseMs = 1000
	s.BackoffJitter = 0
	p, err := New(s, []ResolverConfig{
		{ID: "dead", Addr: dead.addr()},
		{ID: "servfail", Addr: servfail.addr()},
	}, WithRand(constRand(0.5)))
	if err != nil {
		t.Fatal(err)
	}
	defer p.Close()

	start := time.Now()
	if _, err := p.Exchange(context.Background(), dnsQuery(1), ExchangeOptions{Zone: "t.example.com"}); err == nil {
		t.Fatal("expected timeout exchange to fail")
	}
	if elapsed := time.Since(start); elapsed > 2*time.Second {
		t.Fatalf("timeout classification took too long: %s", elapsed)
	}
	d := resolverSnap(t, p, "dead")
	if d.State != string(StateQuarantined) || d.Timeouts != 1 || d.TimeoutStreak != 1 {
		t.Fatalf("dead resolver snapshot = %+v", d)
	}

	if _, err := p.Exchange(context.Background(), dnsQuery(2), ExchangeOptions{Zone: "t.example.com"}); err == nil {
		t.Fatal("expected SERVFAIL exchange to fail")
	}
	sf := resolverSnap(t, p, "servfail")
	if sf.State != string(StateQuarantined) || sf.Servfail != 1 {
		t.Fatalf("servfail resolver snapshot = %+v", sf)
	}

	// Everything is quarantined now: routing fails fast with ErrNoRoute and the
	// error explains why.
	start = time.Now()
	_, err = p.Exchange(context.Background(), dnsQuery(3), ExchangeOptions{Zone: "t.example.com"})
	if !errors.Is(err, ErrNoRoute) {
		t.Fatalf("error = %v, want ErrNoRoute", err)
	}
	if time.Since(start) > 100*time.Millisecond {
		t.Fatalf("ErrNoRoute was not fast: %s", time.Since(start))
	}
}

func TestExchangeContextCancelIsNotAResolverFailure(t *testing.T) {
	dead := startDNSServer(t, func([]byte) []byte { return nil })
	s := DefaultSettings()
	s.QueryTimeoutMs = 5000
	p, err := New(s, []ResolverConfig{{ID: "slow", Addr: dead.addr()}}, WithRand(constRand(0.5)))
	if err != nil {
		t.Fatal(err)
	}
	defer p.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 40*time.Millisecond)
	defer cancel()
	_, err = p.Exchange(ctx, dnsQuery(1), ExchangeOptions{Zone: "t.example.com"})
	if !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("error = %v, want context.DeadlineExceeded", err)
	}
	snap := resolverSnap(t, p, "slow")
	if snap.Failures != 0 || snap.Timeouts != 0 || snap.InFlight != 0 || snap.State != string(StateHealthy) {
		t.Fatalf("caller cancellation was recorded as resolver failure: %+v", snap)
	}
}

func TestExchangeDuplicationRacesTwoResolvers(t *testing.T) {
	// s1 is slower so the duplicate on s2 wins; both must receive the query.
	release := make(chan struct{})
	fast := startDNSServer(t, func(req []byte) []byte {
		return dnsResponse(req, 0)
	})
	slow := startDNSServer(t, func(req []byte) []byte {
		<-release
		return dnsResponse(req, 0)
	})
	defer close(release)

	s := DefaultSettings()
	s.Strategy = StrategyAuto
	s.QueryTimeoutMs = 2000
	s.Duplication = true
	s.DuplicationQPS = 10
	s.DuplicationBurst = 10
	p, err := New(s, []ResolverConfig{
		{ID: "slow", Addr: slow.addr()},
		{ID: "fast", Addr: fast.addr()},
	}, WithRand(constRand(0.5)))
	if err != nil {
		t.Fatal(err)
	}
	defer p.Close()

	res, err := p.Exchange(context.Background(), dnsQuery(7), ExchangeOptions{Zone: "t.example.com"})
	if err != nil {
		t.Fatalf("duplicated exchange: %v", err)
	}
	if !res.Duplicated {
		t.Fatal("result.Duplicated = false, want true")
	}
	if res.ResolverID != "fast" {
		t.Fatalf("winner = %q, want fast", res.ResolverID)
	}
	waitFor(t, 2*time.Second, func() bool {
		return fast.queries.Load() == 1 && slow.queries.Load() == 1
	})
	slowSnap := resolverSnap(t, p, "slow")
	fastSnap := resolverSnap(t, p, "fast")
	if fastSnap.Successes != 1 {
		t.Fatalf("fast successes = %d, want 1", fastSnap.Successes)
	}
	if slowSnap.Successes != 0 || slowSnap.Failures != 0 || slowSnap.InFlight != 0 {
		t.Fatalf("losing duplicate affected slow resolver health: %+v", slowSnap)
	}

	// Burst budget is finite: with the slow primary always winning the race for
	// budget-exhaustion checks, eventually no duplicate is attempted.
	s.Duplication = false
	if err := p.SetSettings(s); err != nil {
		t.Fatal(err)
	}
	res, err = p.Exchange(context.Background(), dnsQuery(8), ExchangeOptions{Zone: "t.example.com"})
	if err != nil {
		t.Fatalf("non-duplicated exchange: %v", err)
	}
	if res.Duplicated {
		t.Fatal("result.Duplicated = true with duplication disabled")
	}
}
