package clone

import (
	"context"
	"errors"
	"io"
	"net"
	"net/netip"
	"sync"
	"time"

	"github.com/sharedpool/dnstt-android/go-core/internal/nettune"
	"github.com/sharedpool/dnstt-android/go-core/socks5"
	"github.com/sharedpool/dnstt-android/go-core/udpgw"
)

const (
	handshakeTimeout  = 15 * time.Second
	udpgwKeepAliveSec = 20
)

type localServer struct {
	ln     net.Listener
	mu     sync.Mutex
	conns  map[net.Conn]struct{}
	closed bool
}

func newLocalServer() (*localServer, error) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return nil, err
	}
	return &localServer{ln: ln, conns: make(map[net.Conn]struct{})}, nil
}

func (s *localServer) track(c net.Conn) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		return false
	}
	s.conns[c] = struct{}{}
	return true
}

func (s *localServer) untrack(c net.Conn) {
	s.mu.Lock()
	delete(s.conns, c)
	s.mu.Unlock()
}

func (s *localServer) Close() {
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		return
	}
	s.closed = true
	conns := make([]net.Conn, 0, len(s.conns))
	for c := range s.conns {
		conns = append(conns, c)
	}
	s.mu.Unlock()
	_ = s.ln.Close()
	for _, c := range conns {
		_ = c.Close()
	}
}

func (c *Clone) acceptLoop() {
	id := c.Config().ID
	for {
		conn, err := c.local.ln.Accept()
		if err != nil {
			if c.ctx.Err() != nil || errors.Is(err, net.ErrClosed) {
				return
			}
			var ne net.Error
			if errors.As(err, &ne) && ne.Timeout() {
				continue
			}
			c.logf("warn", "clone %s local SOCKS accept failed: %v", id, err)
			return
		}
		if !c.local.track(conn) {
			_ = conn.Close()
			return
		}
		c.wg.Add(1)
		go func() {
			defer c.wg.Done()
			defer c.local.untrack(conn)
			c.serveConn(conn)
		}()
	}
}

// serveConn implements the clone-local SOCKS5 upstream: no-auth greeting,
// CONNECT (0x01) via SSH direct-tcpip, and HEV UDP-in-TCP (0x05) via an SSH
// direct-tcpip stream to badvpn udpgw.
func (c *Clone) serveConn(conn net.Conn) {
	defer conn.Close()
	settings := c.pool.Settings()
	opts := nettune.DefaultOptions()
	opts.NoDelay = settings.TCPNoDelay
	if settings.SendBufferBytes > 0 {
		opts.SendBuffer = settings.SendBufferBytes
	}
	if settings.RecvBufferBytes > 0 {
		opts.RecvBuffer = settings.RecvBufferBytes
	}
	nettune.TuneTCP(conn, opts)
	_ = conn.SetDeadline(time.Now().Add(handshakeTimeout))
	if err := socks5.ServerHandshake(conn); err != nil {
		return
	}
	req, err := socks5.ReadRequest(conn)
	if err != nil {
		return
	}
	_ = conn.SetDeadline(time.Time{})
	switch req.Cmd {
	case socks5.CmdConnect:
		c.handleConnect(conn, req.Dest)
	case socks5.CmdUDPInTCP:
		c.handleUDP(conn)
	default:
		_ = socks5.WriteReplyCode(conn, socks5.RepCommandNotSupported)
	}
}

func (c *Clone) handleConnect(conn net.Conn, dest socks5.Addr) {
	if limit := c.pool.Settings().TCPConcurrency; limit > 0 && c.tcpStreams.Load() >= int64(limit) {
		_ = socks5.WriteReplyCode(conn, socks5.RepGeneralFailure)
		return
	}
	client, err := c.currentSSH()
	if err != nil {
		_ = socks5.WriteReplyCode(conn, socks5.RepGeneralFailure)
		return
	}
	ctx, cancel := context.WithTimeout(c.ctx, cloneDialTimeout())
	defer cancel()
	ch, err := openSSHDirectTCP(ctx, client, dest.Host, dest.Port)
	if err != nil {
		_ = socks5.WriteReplyCode(conn, socks5.ErrorToReply(err))
		return
	}
	defer ch.Close()
	if err := socks5.WriteReplyCode(conn, socks5.RepSuccess); err != nil {
		return
	}
	c.tcpStreams.Add(1)
	defer c.tcpStreams.Add(-1)
	c.activeStreams.Add(1)
	defer c.activeStreams.Add(-1)
	relayBidirectional(conn, ch, c.addTx, c.addRx)
}

func (c *Clone) handleUDP(conn net.Conn) {
	if limit := c.pool.Settings().UDPConcurrency; limit > 0 && c.udpStreams.Load() >= int64(limit) {
		_ = socks5.WriteReplyCode(conn, socks5.RepGeneralFailure)
		return
	}
	client, err := c.currentSSH()
	if err != nil {
		_ = socks5.WriteReplyCode(conn, socks5.RepGeneralFailure)
		return
	}
	cfg := c.Config()
	ctx, cancel := context.WithTimeout(c.ctx, cloneDialTimeout())
	defer cancel()
	stream, err := openSSHDirectTCP(ctx, client, cfg.UDPGW.Host, uint16(cfg.UDPGW.Port))
	if err != nil {
		c.logf("debug", "clone %s udpgw dial %s:%d failed: %v", cfg.ID, cfg.UDPGW.Host, cfg.UDPGW.Port, err)
		_ = socks5.WriteReplyCode(conn, socks5.ErrorToReply(err))
		return
	}

	// Confirm the SOCKS request before starting the udpgw session so that no
	// HEV UDP-in-TCP frame can be written before the client expects one.
	if err := socks5.WriteReplyCode(conn, socks5.RepSuccess); err != nil {
		_ = stream.Close()
		return
	}
	c.udpStreams.Add(1)
	defer c.udpStreams.Add(-1)
	c.bridgeUDP(conn, stream, cfg)
}

// bridgeUDP shuttles HEV UDP-in-TCP frames (from conn) to badvpn udpgw packets
// (on stream), resolving HEV mapdns domain destinations through the shared
// resolver pool. The SOCKS success reply must already have been written to conn.
//
// Reply frames carry the numeric source address returned by udpgw. That is
// sufficient for HEV: for domain-mapped flows HEV remembers the originating
// lwIP socket (self->addr/self->port) and injects every inbound datagram of
// that UDP session into it regardless of the frame address; for IP flows the
// numeric address is exactly what lwIP expects.
func (c *Clone) bridgeUDP(conn net.Conn, stream io.ReadWriteCloser, cfg Config) {
	settings := c.pool.Settings()
	var connWriteMu sync.Mutex
	sess := udpgw.NewSession(stream, uint16(c.conidSeq.Add(1)))
	sess.SetHandlers(
		func(addr netip.AddrPort, payload []byte) {
			connWriteMu.Lock()
			werr := socks5.WriteFrame(conn, socks5.Frame{Dest: socks5.AddrFromAddrPort(addr), Payload: payload})
			connWriteMu.Unlock()
			if werr != nil {
				sess.Close()
				return
			}
			c.addRx(int64(len(payload)))
		},
		func(error) {
			// Unblock the client-frame reader below if the udpgw stream dies.
			_ = conn.Close()
		},
	)
	sess.Start()
	defer sess.Close()
	c.activeStreams.Add(1)
	defer c.activeStreams.Add(-1)

	stopKeepalive := make(chan struct{})
	defer close(stopKeepalive)
	go func() {
		ticker := time.NewTicker(udpgwKeepAliveSec * time.Second)
		defer ticker.Stop()
		for {
			select {
			case <-stopKeepalive:
				return
			case <-sess.Done():
				return
			case <-ticker.C:
				if err := sess.SendKeepalive(); err != nil {
					return
				}
			}
		}
	}()

	for {
		frame, ferr := socks5.ReadFrame(conn)
		if ferr != nil {
			return
		}
		if settings.RejectQuic && frame.Dest.Port == 443 {
			// Drop QUIC so the app falls back to TCP/HTTPS.
			continue
		}
		ap, rerr := c.udpDestination(cfg, frame.Dest)
		if rerr != nil {
			c.logf("debug", "clone %s udp destination %s: %v", cfg.ID, frame.Dest.HostPort(), rerr)
			continue
		}
		c.addTx(int64(len(frame.Payload)))
		if serr := sess.Send(ap, frame.Payload); serr != nil {
			return
		}
	}
}

// udpDestination converts an HEV frame destination into an IP:port that badvpn
// udpgw can forward. HEV's mapdns produces domain names for hostname-based UDP
// flows, so those are resolved through the shared resolver pool (cached).
func (c *Clone) udpDestination(cfg Config, dest socks5.Addr) (netip.AddrPort, error) {
	if dest.Port == 0 {
		return netip.AddrPort{}, errors.New("port 0")
	}
	switch dest.Atyp {
	case socks5.AtypIPv4, socks5.AtypIPv6:
		return dest.AddrPort()
	case socks5.AtypDomain:
		if cfg.UDPGW.DisableDomainResolve {
			return netip.AddrPort{}, errors.New("domain destination disabled (udpgw only accepts IP addresses)")
		}
		ip, err := c.resolveHost(c.ctx, dest.Host)
		if err != nil {
			return netip.AddrPort{}, err
		}
		return netip.AddrPortFrom(ip, dest.Port), nil
	default:
		return netip.AddrPort{}, errors.New("unsupported address type")
	}
}

// countingWriter invokes add after each successful write to track relay bytes.
type countingWriter struct {
	w   io.Writer
	add func(int64)
}

func (cw *countingWriter) Write(p []byte) (int, error) {
	n, err := cw.w.Write(p)
	if n > 0 && cw.add != nil {
		cw.add(int64(n))
	}
	return n, err
}

type closeWriter interface{ CloseWrite() error }

func halfCloseWrite(c net.Conn) {
	if cw, ok := c.(closeWriter); ok {
		_ = cw.CloseWrite()
	}
}

// halfCloseGrace bounds how long a relay keeps the reverse direction open after
// one direction has finished cleanly. It lets in-flight responses drain after a
// client half-close without leaking relays against servers that ignore EOF.
const halfCloseGrace = 15 * time.Second

// relayBidirectional copies bytes in both directions and counts client→upstream
// as tx and upstream→client as rx. When one direction ends cleanly it half-closes
// the peer; a hard error closes both sides. If the other direction does not
// finish within halfCloseGrace, both sides are closed to avoid leaking relays.
func relayBidirectional(client, upstream net.Conn, onTx, onRx func(int64)) {
	var wg sync.WaitGroup
	wg.Add(2)
	firstDone := make(chan struct{})
	var firstOnce sync.Once
	signalFirst := func() { firstOnce.Do(func() { close(firstDone) }) }
	go func() {
		defer wg.Done()
		defer signalFirst()
		_, err := io.Copy(&countingWriter{w: upstream, add: onTx}, client)
		if err != nil {
			_ = client.Close()
			_ = upstream.Close()
			return
		}
		halfCloseWrite(upstream)
	}()
	go func() {
		defer wg.Done()
		defer signalFirst()
		_, err := io.Copy(&countingWriter{w: client, add: onRx}, upstream)
		if err != nil {
			_ = client.Close()
			_ = upstream.Close()
			return
		}
		halfCloseWrite(client)
	}()
	done := make(chan struct{})
	go func() {
		wg.Wait()
		close(done)
	}()
	// The grace timer starts only after the first direction has finished, so
	// long-lived idle connections are never cut off by it.
	select {
	case <-done:
	case <-firstDone:
		timer := time.NewTimer(halfCloseGrace)
		defer timer.Stop()
		select {
		case <-done:
		case <-timer.C:
			_ = client.Close()
			_ = upstream.Close()
			<-done
		}
	}
}
