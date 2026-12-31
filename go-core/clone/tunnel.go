package clone

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"sync"
	"sync/atomic"
	"time"

	"github.com/sharedpool/dnstt-android/go-core/internal/dnstt/dns"
	dnsttnoise "github.com/sharedpool/dnstt-android/go-core/internal/dnstt/noise"
	"github.com/sharedpool/dnstt-android/go-core/internal/dnstt/turbotunnel"
	"github.com/sharedpool/dnstt-android/go-core/internal/dnstt/wire"
	"github.com/sharedpool/dnstt-android/go-core/pool"
	"github.com/xtaci/kcp-go/v5"
	"github.com/xtaci/smux"
	"golang.org/x/crypto/ssh"
)

const (
	// id is the smux session idle timeout used by dnstt-client.
	smuxIdleTimeout = 2 * time.Minute
)

// dnsNameCapacity mirrors dnstt-client's encoding capacity calculation: the
// number of bytes left for encoded data once the tunnel domain is appended.
func dnsNameCapacity(domain dns.Name) int {
	capacity := 255
	capacity -= 1 // terminating zero length octet
	for _, label := range domain {
		capacity -= len(label) + 1
	}
	capacity = capacity * 63 / 64 // base32 labels are at most 63 chars, 64 octets with length
	capacity = capacity * 5 / 8   // base32 expands 5 bytes to 8 characters
	return capacity
}

// tunnelMTU derives the KCP MTU from the domain, matching dnstt-client:
// client ID (8) + padding length prefix (1) + padding (3) + data length prefix (1).
func tunnelMTU(domain dns.Name) int {
	return dnsNameCapacity(domain) - 8 - 1 - 3 - 1
}

type dnsPacketAddr string

func (a dnsPacketAddr) Network() string { return "dns" }
func (a dnsPacketAddr) String() string  { return string(a) }

type dnsResponse struct {
	data []byte
	from net.Addr
}

// routerTransport adapts the shared resolver pool to the net.PacketConn that
// libdnstt's DNSPacketConn expects. Each outgoing DNS query is dispatched
// asynchronously through pool.Exchange, so multiple tunnel queries can be in
// flight concurrently and are shared (and load-balanced) with every other
// active clone.
type routerTransport struct {
	pool *pool.Pool
	zone string
	addr net.Addr
	logf func(level, format string, args ...interface{})

	ctx       context.Context
	cancel    context.CancelFunc
	jobs      chan []byte
	responses chan dnsResponse
	closeOnce sync.Once
	wg        sync.WaitGroup
	lastID    atomic.Value
}

func newRouterTransport(p *pool.Pool, zone string, logf func(level, format string, args ...interface{})) *routerTransport {
	if logf == nil {
		logf = func(string, string, ...interface{}) {}
	}
	ctx, cancel := context.WithCancel(context.Background())
	settings := p.Settings()
	workers := settings.TransportWorkers
	t := &routerTransport{
		pool:      p,
		zone:      zone,
		addr:      dnsPacketAddr("dnstt:" + zone),
		logf:      logf,
		ctx:       ctx,
		cancel:    cancel,
		responses: make(chan dnsResponse, max(256, workers*8)),
	}
	t.lastID.Store("")
	// Size the send queue generously so bursts from KCP are never dropped by a
	// full queue; WriteTo applies backpressure instead of failing.
	t.jobs = make(chan []byte, max(128, workers*4))
	for i := 0; i < workers; i++ {
		t.wg.Add(1)
		go t.worker()
	}
	return t
}

func (t *routerTransport) worker() {
	defer t.wg.Done()
	for {
		select {
		case <-t.ctx.Done():
			return
		case q := <-t.jobs:
			res, err := t.pool.Exchange(t.ctx, q, pool.ExchangeOptions{Zone: t.zone})
			if err != nil {
				if t.ctx.Err() == nil {
					t.logf("debug", "tunnel query via %s failed: %v", t.zone, err)
				}
				continue
			}
			if res.ResolverID != "" {
				t.lastID.Store(res.ResolverID)
			}
			select {
			case t.responses <- dnsResponse{data: res.Response, from: t.addr}:
			case <-t.ctx.Done():
				return
			}
		}
	}
}

// LastResolver returns the resolver that most recently delivered a tunnel
// response, for per-clone telemetry.
func (t *routerTransport) LastResolver() string {
	if v, ok := t.lastID.Load().(string); ok {
		return v
	}
	return ""
}

func (t *routerTransport) ReadFrom(p []byte) (int, net.Addr, error) {
	select {
	case <-t.ctx.Done():
		return 0, nil, net.ErrClosed
	case res := <-t.responses:
		n := copy(p, res.data)
		return n, res.from, nil
	}
}

func (t *routerTransport) WriteTo(p []byte, _ net.Addr) (int, error) {
	buf := make([]byte, len(p))
	copy(buf, p)
	select {
	case <-t.ctx.Done():
		return 0, net.ErrClosed
	case t.jobs <- buf:
		return len(buf), nil
	}
}

func (t *routerTransport) Close() error {
	t.closeOnce.Do(func() {
		t.cancel()
		t.wg.Wait()
	})
	return nil
}

func (t *routerTransport) LocalAddr() net.Addr                { return t.addr }
func (t *routerTransport) SetDeadline(time.Time) error        { return nil }
func (t *routerTransport) SetReadDeadline(time.Time) error    { return nil }
func (t *routerTransport) SetWriteDeadline(time.Time) error   { return nil }

// tunnel owns the full dnstt stack for one clone: resolver-backed transport,
// DNS packet encoding, KCP, Noise and a smux session. Every SSH connection and
// channel opened by the clone runs as a smux stream over this tunnel.
type tunnel struct {
	cfg       Config
	rt        *routerTransport
	dnsConn   *wire.DNSPacketConn
	kcpConn   *kcp.UDPSession
	noiseConn io.ReadWriteCloser
	smuxSess  *smux.Session
	mtu       int
	closeOnce sync.Once
	// lastRx is when the SSH stream last delivered bytes (Unix nanoseconds).
	lastRx atomic.Int64
}

// rxStampConn records inbound activity so that a busy tunnel is not mistaken
// for a dead one.
type rxStampConn struct {
	net.Conn
	last *atomic.Int64
}

func (c rxStampConn) Read(p []byte) (int, error) {
	n, err := c.Conn.Read(p)
	if n > 0 {
		c.last.Store(time.Now().UnixNano())
	}
	return n, err
}

// receivedWithin reports whether any SSH bytes arrived during the last d.
func (t *tunnel) receivedWithin(d time.Duration) bool {
	return time.Since(time.Unix(0, t.lastRx.Load())) < d
}

func dialTunnel(ctx context.Context, p *pool.Pool, cfg Config, logf func(level, format string, args ...interface{})) (*tunnel, error) {
	domain, err := dns.ParseName(cfg.Domain)
	if err != nil {
		return nil, fmt.Errorf("parse tunnel domain: %w", err)
	}
	pubkey, err := dnsttnoise.DecodeKey(cfg.PublicKey)
	if err != nil {
		return nil, fmt.Errorf("decode server public key: %w", err)
	}
	mtu := tunnelMTU(domain)
	if mtu < minTunnelMTU {
		return nil, fmt.Errorf("domain %q leaves only %d bytes for the tunnel payload", cfg.Domain, mtu)
	}

	settings := p.Settings()
	rt := newRouterTransport(p, cfg.Domain, logf)
	t := &tunnel{cfg: cfg, rt: rt, mtu: mtu}
	cleanup := func() {
		// Close dnsConn first so its loops observe the done channel, then close
		// the pool transport to unblock recvLoop's ReadFrom and cancel in-flight
		// queries.
		if t.dnsConn != nil {
			_ = t.dnsConn.Close()
		}
		rt.Close()
		if t.smuxSess != nil {
			_ = t.smuxSess.Close()
		}
		if t.noiseConn != nil {
			_ = t.noiseConn.Close()
		}
		if t.kcpConn != nil {
			_ = t.kcpConn.Close()
		}
	}

	t.dnsConn = wire.NewDNSPacketConn(rt, rt.LocalAddr(), domain)
	kcpConn, err := kcp.NewConn2(rt.LocalAddr(), nil, 0, 0, t.dnsConn)
	if err != nil {
		cleanup()
		return nil, fmt.Errorf("open KCP session: %w", err)
	}
	t.kcpConn = kcpConn
	// Settings mirror dnstt-client so the client interoperates with dnstt-server.
	kcpConn.SetStreamMode(true)
	// nc=1 disables the dynamic congestion window; dnstt relies on its own
	// query-driven flow control rather than TCP-like congestion control.
	if settings.KCPLowLatency {
		// Low-latency profile: immediate sends, 10 ms flush, fast resend (2),
		// congestion window still disabled. Trades duplicate queries for lower
		// latency on stable links.
		kcpConn.SetNoDelay(1, 10, 2, 1)
	} else {
		kcpConn.SetNoDelay(0, 0, 0, 1)
	}
	window := settings.KCPWindowSize
	if window <= 0 {
		window = turbotunnel.QueueSize / 2
	}
	kcpConn.SetWindowSize(window, window)
	if ok := kcpConn.SetMtu(mtu); !ok {
		cleanup()
		return nil, fmt.Errorf("KCP rejected MTU %d", mtu)
	}

	// Noise handshake. It blocks reading from KCP, so run it in a goroutine and
	// abandon it if the connection or caller context is cancelled.
	type handshakeResult struct {
		rw  io.ReadWriteCloser
		err error
	}
	hsCh := make(chan handshakeResult, 1)
	go func() {
		rw, herr := dnsttnoise.NewClient(kcpConn, pubkey)
		hsCh <- handshakeResult{rw: rw, err: herr}
	}()
	var rw io.ReadWriteCloser
	select {
	case res := <-hsCh:
		if res.err != nil {
			cleanup()
			return nil, fmt.Errorf("Noise handshake: %w", res.err)
		}
		rw = res.rw
	case <-ctx.Done():
		cleanup()
		return nil, fmt.Errorf("Noise handshake: %w", ctx.Err())
	}
	t.noiseConn = rw

	if settings.MuxEnabled {
		smuxCfg := smux.DefaultConfig()
		smuxCfg.Version = 2
		smuxCfg.KeepAliveTimeout = smuxIdleTimeout
		streamBuf := 1 * 1024 * 1024
		if settings.SmuxStreamBufferKb > 0 {
			streamBuf = settings.SmuxStreamBufferKb * 1024
		}
		smuxCfg.MaxStreamBuffer = streamBuf
		sess, err := smux.Client(rw, smuxCfg)
		if err != nil {
			cleanup()
			return nil, fmt.Errorf("open smux session: %w", err)
		}
		t.smuxSess = sess
	}
	return t, nil
}

func (t *tunnel) Close() {
	t.closeOnce.Do(func() {
		// Mark DNSPacketConn done first so its recv/send loops exit cleanly, then
		// close the pool transport to unblock recvLoop and cancel in-flight
		// queries before waiting for them.
		if t.dnsConn != nil {
			_ = t.dnsConn.Close()
		}
		t.rt.Close()
		if t.smuxSess != nil {
			_ = t.smuxSess.Close()
		}
		if t.kcpConn != nil {
			_ = t.kcpConn.Close()
		}
		if t.noiseConn != nil {
			_ = t.noiseConn.Close()
		}
	})
}

// lastResolver reports the resolver that last served this tunnel.
func (t *tunnel) lastResolver() string { return t.rt.LastResolver() }

// openSSH opens a fresh smux stream and runs the SSH handshake over it. The
// returned client multiplexes all TCP forwards and UDPGW streams of this clone.
func (t *tunnel) openSSH(ctx context.Context, cfg Config) (*ssh.Client, error) {
	sshCfg, err := buildSSHClientConfig(cfg)
	if err != nil {
		return nil, err
	}
	var stream net.Conn
	if t.smuxSess != nil {
		st, err := t.smuxSess.OpenStream()
		if err != nil {
			return nil, fmt.Errorf("open smux stream: %w", err)
		}
		stream = st
	} else {
		// Mux disabled: run the single SSH connection directly over Noise/KCP.
		stream = rawStreamConn{t.noiseConn}
	}
	type hsResult struct {
		conn ssh.Conn
		chans <-chan ssh.NewChannel
		reqs <-chan *ssh.Request
		err   error
	}
	ch := make(chan hsResult, 1)
	go func() {
		c, chans, reqs, e := ssh.NewClientConn(rxStampConn{Conn: stream, last: &t.lastRx}, cfg.SSH.Addr, sshCfg)
		ch <- hsResult{conn: c, chans: chans, reqs: reqs, err: e}
	}()
	select {
	case res := <-ch:
		if res.err != nil {
			_ = stream.Close()
			return nil, fmt.Errorf("ssh handshake: %w", res.err)
		}
		return ssh.NewClient(res.conn, res.chans, res.reqs), nil
	case <-ctx.Done():
		_ = stream.Close()
		return nil, fmt.Errorf("ssh handshake: %w", ctx.Err())
	}
}

// rawStreamConn adapts the Noise stream to net.Conn when smux is disabled.
type rawStreamConn struct {
	io.ReadWriteCloser
}

func (rawStreamConn) LocalAddr() net.Addr                { return dnsPacketAddr("noise-local") }
func (rawStreamConn) RemoteAddr() net.Addr               { return dnsPacketAddr("noise-remote") }
func (rawStreamConn) SetDeadline(time.Time) error        { return nil }
func (rawStreamConn) SetReadDeadline(time.Time) error    { return nil }
func (rawStreamConn) SetWriteDeadline(time.Time) error   { return nil }

func isClosedError(err error) bool {
	if err == nil {
		return false
	}
	return errors.Is(err, io.EOF) || errors.Is(err, io.ErrClosedPipe) || errors.Is(err, net.ErrClosed) || errors.Is(err, smux.ErrInvalidProtocol)
}
