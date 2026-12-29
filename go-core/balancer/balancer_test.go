package balancer

import (
	"io"
	"net"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sharedpool/dnstt-android/go-core/socks5"
)

// fakeUpstream is a minimal clone-local SOCKS5 upstream with configurable
// failure behavior.
type fakeUpstream struct {
	ln       net.Listener
	mode     string
	accepted atomic.Int64

	mu     sync.Mutex
	conns  map[net.Conn]struct{}
	closed bool
	wg     sync.WaitGroup
}

const (
	modeEcho             = "echo"               // SOCKS success, then echo bytes
	modeHangReply        = "hang-reply"         // accept request, never reply
	modeHangAfterConnect = "hang-after-connect" // reply success, read and discard
	modeClose            = "close"              // close as soon as accepted
)

func startFakeUpstream(t *testing.T, mode string) *fakeUpstream {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("fake upstream listen: %v", err)
	}
	f := &fakeUpstream{ln: ln, mode: mode, conns: make(map[net.Conn]struct{})}
	f.wg.Add(1)
	go func() {
		defer f.wg.Done()
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			f.accepted.Add(1)
			f.mu.Lock()
			if f.closed {
				f.mu.Unlock()
				_ = conn.Close()
				return
			}
			f.conns[conn] = struct{}{}
			f.mu.Unlock()
			f.wg.Add(1)
			go func() {
				defer f.wg.Done()
				defer func() {
					f.mu.Lock()
					delete(f.conns, conn)
					f.mu.Unlock()
					_ = conn.Close()
				}()
				f.handle(conn)
			}()
		}
	}()
	t.Cleanup(f.close)
	return f
}

func (f *fakeUpstream) addr() string { return f.ln.Addr().String() }

func (f *fakeUpstream) close() {
	f.mu.Lock()
	if f.closed {
		f.mu.Unlock()
		return
	}
	f.closed = true
	conns := make([]net.Conn, 0, len(f.conns))
	for c := range f.conns {
		conns = append(conns, c)
	}
	f.mu.Unlock()
	_ = f.ln.Close()
	for _, c := range conns {
		_ = c.Close()
	}
	f.wg.Wait()
}

func (f *fakeUpstream) handle(conn net.Conn) {
	if f.mode == modeClose {
		return
	}
	if err := socks5.ServerHandshake(conn); err != nil {
		return
	}
	if _, err := socks5.ReadRequest(conn); err != nil {
		return
	}
	switch f.mode {
	case modeEcho:
		if err := socks5.WriteReplyCode(conn, socks5.RepSuccess); err != nil {
			return
		}
		_, _ = io.Copy(conn, conn)
	case modeHangReply:
		_, _ = io.Copy(io.Discard, conn)
	case modeHangAfterConnect:
		if err := socks5.WriteReplyCode(conn, socks5.RepSuccess); err != nil {
			return
		}
		_, _ = io.Copy(io.Discard, conn)
	}
}

func startBalancer(t *testing.T, cfg Config) *Balancer {
	t.Helper()
	cfg.ListenAddr = "127.0.0.1:0"
	b, err := New(cfg, nil)
	if err != nil {
		t.Fatalf("balancer.New: %v", err)
	}
	t.Cleanup(b.Close)
	return b
}

func dialThrough(t *testing.T, addr string, cmd byte) (net.Conn, byte) {
	t.Helper()
	conn, err := net.DialTimeout("tcp", addr, 2*time.Second)
	if err != nil {
		t.Fatalf("dial balancer: %v", err)
	}
	_ = conn.SetDeadline(time.Now().Add(5 * time.Second))
	if err := socks5.ClientHandshake(conn); err != nil {
		_ = conn.Close()
		t.Fatalf("balancer handshake: %v", err)
	}
	dest, _ := socks5.ParseAddr("93.184.216.34:80", 0)
	if err := socks5.WriteRequest(conn, cmd, dest); err != nil {
		_ = conn.Close()
		t.Fatalf("balancer request: %v", err)
	}
	rep, _, err := socks5.ReadReply(conn)
	if err != nil {
		_ = conn.Close()
		t.Fatalf("balancer reply: %v", err)
	}
	_ = conn.SetDeadline(time.Time{})
	return conn, rep
}

func waitUntil(t *testing.T, timeout time.Duration, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for %s", what)
}

func upstreamStat(t *testing.T, b *Balancer, id string) UpstreamStat {
	t.Helper()
	for _, u := range b.Stats().Upstreams {
		if u.ID == id {
			return u
		}
	}
	t.Fatalf("upstream %q not in stats", id)
	return UpstreamStat{}
}

func testConfig() Config {
	c := DefaultConfig()
	c.HedgeDelayMs = 40
	c.StallTimeoutMs = 1000
	c.MaxAttempts = 3
	c.CooldownBaseMs = 200
	c.CooldownMaxMs = 2000
	c.DialTimeoutMs = 2000
	return c
}

func TestConfigValidation(t *testing.T) {
	if err := DefaultConfig().Validate(); err != nil {
		t.Fatalf("default config invalid: %v", err)
	}
	bad := []Config{
		{ListenAddr: "0.0.0.0:1080", HedgeDelayMs: 100, StallTimeoutMs: 1000, MaxAttempts: 1, CooldownBaseMs: 1000, CooldownMaxMs: 1000, DialTimeoutMs: 1000},
		{ListenAddr: "127.0.0.1:0", HedgeDelayMs: 1, StallTimeoutMs: 1000, MaxAttempts: 1, CooldownBaseMs: 1000, CooldownMaxMs: 1000, DialTimeoutMs: 1000},
		{ListenAddr: "127.0.0.1:0", HedgeDelayMs: 100, StallTimeoutMs: 500, MaxAttempts: 1, CooldownBaseMs: 1000, CooldownMaxMs: 1000, DialTimeoutMs: 1000},
		{ListenAddr: "127.0.0.1:0", HedgeDelayMs: 100, StallTimeoutMs: -1, MaxAttempts: 0 /* normalized */, CooldownBaseMs: 1000, CooldownMaxMs: 1000, DialTimeoutMs: 1000},
	}
	for i, c := range bad {
		c = c.Normalize()
		if i == 3 {
			// -1 disables stall detection and is valid.
			if err := c.Validate(); err != nil {
				t.Fatalf("case %d: stall disabled should be valid: %v", i, err)
			}
			continue
		}
		if err := c.Validate(); err == nil {
			t.Fatalf("case %d: expected validation error for %+v", i, c)
		}
	}
	// localhost is accepted and normalized to 127.0.0.1.
	b, err := New(Config{ListenAddr: "localhost:0"}, nil)
	if err != nil {
		t.Fatalf("localhost listen: %v", err)
	}
	defer b.Close()
	if got := b.ListenAddr(); len(got) < 10 || got[:10] != "127.0.0.1:" {
		t.Fatalf("ListenAddr = %q", got)
	}
}

func TestNoUpstreamsReturnsFailure(t *testing.T) {
	b := startBalancer(t, testConfig())
	conn, rep := dialThrough(t, b.ListenAddr(), socks5.CmdConnect)
	defer conn.Close()
	if rep != socks5.RepGeneralFailure {
		t.Fatalf("reply = %#x, want general failure", rep)
	}
}

// TestBalancerHedgedFailoverWhenPrimaryStalls verifies that a clone which
// accepts the request but never answers the SOCKS handshake is bypassed after
// HedgeDelayMs without waiting for the dial timeout.
func TestBalancerHedgedFailoverWhenPrimaryStalls(t *testing.T) {
	stalled := startFakeUpstream(t, modeHangReply)
	echo := startFakeUpstream(t, modeEcho)
	cfg := testConfig()
	cfg.HedgeDelayMs = 40
	b := startBalancer(t, cfg)
	b.UpsertUpstream("a-stalled", stalled.addr())
	b.UpsertUpstream("b-healthy", echo.addr())

	start := time.Now()
	conn, rep := dialThrough(t, b.ListenAddr(), socks5.CmdConnect)
	elapsed := time.Since(start)
	if rep != socks5.RepSuccess {
		t.Fatalf("reply = %#x, want success", rep)
	}
	if elapsed > 1500*time.Millisecond {
		t.Fatalf("hedged failover took %s; expected bypass soon after the 40ms hedge delay", elapsed)
	}
	if stalled.accepted.Load() == 0 {
		t.Fatal("primary stalled upstream was never tried")
	}

	if _, err := conn.Write([]byte("ping")); err != nil {
		t.Fatal(err)
	}
	_ = conn.SetReadDeadline(time.Now().Add(2 * time.Second))
	buf := make([]byte, 4)
	if _, err := io.ReadFull(conn, buf); err != nil {
		t.Fatalf("read echo: %v", err)
	}
	if string(buf) != "ping" {
		t.Fatalf("echo = %q", buf)
	}
	_ = conn.Close()

	st := upstreamStat(t, b, "b-healthy")
	if st.Successes != 1 {
		t.Fatalf("healthy upstream successes = %d, want 1", st.Successes)
	}
	waitUntil(t, 2*time.Second, "relay teardown", func() bool {
		return b.Stats().ActiveRelays == 0
	})
	stats := b.Stats()
	if stats.TxBytes != 4 || stats.RxBytes != 4 {
		t.Fatalf("aggregate counters tx=%d rx=%d, want 4/4", stats.TxBytes, stats.RxBytes)
	}
}

// TestBalancerFailoverOnDeadUpstream verifies failover when the primary clone
// listener closes connections immediately, and that the failed clone is
// penalized in subsequent rankings.
func TestBalancerFailoverOnDeadUpstream(t *testing.T) {
	dead := startFakeUpstream(t, modeClose)
	echo := startFakeUpstream(t, modeEcho)
	b := startBalancer(t, testConfig())
	b.UpsertUpstream("a-dead", dead.addr())
	b.UpsertUpstream("b-healthy", echo.addr())

	for i := 0; i < 2; i++ {
		conn, rep := dialThrough(t, b.ListenAddr(), socks5.CmdConnect)
		if rep != socks5.RepSuccess {
			t.Fatalf("request %d: reply = %#x, want success", i, rep)
		}
		_, _ = conn.Write([]byte("ok"))
		_ = conn.SetReadDeadline(time.Now().Add(2 * time.Second))
		buf := make([]byte, 2)
		if _, err := io.ReadFull(conn, buf); err != nil || string(buf) != "ok" {
			t.Fatalf("request %d echo: %q, %v", i, buf, err)
		}
		_ = conn.Close()
	}

	deadStat := upstreamStat(t, b, "a-dead")
	if deadStat.Failures == 0 {
		t.Fatalf("dead upstream was never penalized: %+v", deadStat)
	}
	healthyStat := upstreamStat(t, b, "b-healthy")
	if healthyStat.Successes != 2 {
		t.Fatalf("healthy upstream successes = %d, want 2", healthyStat.Successes)
	}
	waitUntil(t, 2*time.Second, "relay teardown", func() bool {
		return b.Stats().ActiveRelays == 0
	})
}

// TestBalancerStallDetection verifies that a CONNECT relay which has pending
// client bytes and receives nothing from the clone is closed after
// StallTimeoutMs and the clone is penalized.
func TestBalancerStallDetection(t *testing.T) {
	stalling := startFakeUpstream(t, modeHangAfterConnect)
	cfg := testConfig()
	cfg.StallTimeoutMs = 1000
	cfg.MaxAttempts = 1
	b := startBalancer(t, cfg)
	b.UpsertUpstream("s-stalled", stalling.addr())

	conn, rep := dialThrough(t, b.ListenAddr(), socks5.CmdConnect)
	if rep != socks5.RepSuccess {
		t.Fatalf("reply = %#x, want success", rep)
	}
	if _, err := conn.Write([]byte("request that will never be answered")); err != nil {
		t.Fatal(err)
	}
	start := time.Now()
	_ = conn.SetReadDeadline(time.Now().Add(4 * time.Second))
	buf := make([]byte, 16)
	_, err := conn.Read(buf)
	elapsed := time.Since(start)
	_ = conn.Close()
	if err == nil {
		t.Fatal("expected stalled relay to be closed, read succeeded")
	}
	if ne, ok := err.(net.Error); ok && ne.Timeout() {
		t.Fatal("client read timed out; balancer did not close the stalled relay")
	}
	if elapsed < 800*time.Millisecond {
		t.Fatalf("relay closed after %s, before the 1s stall timeout", elapsed)
	}
	if elapsed > 3500*time.Millisecond {
		t.Fatalf("stall detection took %s, too slow", elapsed)
	}

	waitUntil(t, 2*time.Second, "stalled relay teardown", func() bool {
		return b.Stats().ActiveRelays == 0
	})
	st := upstreamStat(t, b, "s-stalled")
	if st.Failures == 0 || st.FailStreak == 0 {
		t.Fatalf("stalled upstream was not penalized: %+v", st)
	}
}

// TestBalancerUDPInTCPNotStalled verifies that the stall watchdog never closes
// a UDP-in-TCP (CMD 0x05) session: those are long-lived byte pipes whose peer
// answers are asynchronous and may legitimately never arrive.
func TestBalancerUDPInTCPNotStalled(t *testing.T) {
	quiet := startFakeUpstream(t, modeHangAfterConnect)
	cfg := testConfig()
	cfg.StallTimeoutMs = 1000
	cfg.MaxAttempts = 1
	b := startBalancer(t, cfg)
	b.UpsertUpstream("q-quiet", quiet.addr())

	conn, rep := dialThrough(t, b.ListenAddr(), socks5.CmdUDPInTCP)
	if rep != socks5.RepSuccess {
		t.Fatalf("reply = %#x, want success", rep)
	}
	defer conn.Close()
	// Write a frame-like payload and deliberately never read a reply.
	if _, err := conn.Write([]byte{0, 5, 10, 1, 1, 2, 3, 4, 0, 53, 1, 2, 3, 4, 5}); err != nil {
		t.Fatal(err)
	}
	time.Sleep(1400 * time.Millisecond)
	stats := b.Stats()
	if stats.ActiveRelays != 1 {
		t.Fatalf("UDP-in-TCP relay was closed by stall detection: activeRelays=%d", stats.ActiveRelays)
	}
	if st := upstreamStat(t, b, "q-quiet"); st.Failures != 0 {
		t.Fatalf("quiet UDP-in-TCP upstream was penalized: %+v", st)
	}
	_ = conn.Close()
	waitUntil(t, 2*time.Second, "udp relay teardown", func() bool {
		return b.Stats().ActiveRelays == 0
	})
}

func TestRemoveUpstreamClosesItsRelays(t *testing.T) {
	echo := startFakeUpstream(t, modeEcho)
	cfg := testConfig()
	cfg.MaxAttempts = 1
	b := startBalancer(t, cfg)
	b.UpsertUpstream("only", echo.addr())

	conn, rep := dialThrough(t, b.ListenAddr(), socks5.CmdConnect)
	defer conn.Close()
	if rep != socks5.RepSuccess {
		t.Fatalf("reply = %#x", rep)
	}
	b.RemoveUpstream("only")
	_ = conn.SetReadDeadline(time.Now().Add(2 * time.Second))
	buf := make([]byte, 4)
	if _, err := conn.Read(buf); err == nil {
		t.Fatal("expected relay to be closed after upstream removal")
	}
	waitUntil(t, 2*time.Second, "relay teardown", func() bool {
		return b.Stats().ActiveRelays == 0
	})
	if len(b.Stats().Upstreams) != 0 {
		t.Fatalf("removed upstream still present: %+v", b.Stats().Upstreams)
	}
}
