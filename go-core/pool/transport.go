package pool

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"fmt"
	"net"
	"sync"
	"syscall"
	"time"
)

const (
	dnsHeaderLen      = 12
	rcodeNoError      = 0
	rcodeServfail     = 2
	rcodeNXDomain     = 3
	rcodeRefused      = 5
	udpReadBufferSize = 1 << 20
)

var errQueryTimeout = errors.New("dns query timeout")

type failureError struct {
	kind FailureKind
	msg  string
}

func (e *failureError) Error() string { return e.msg }

type udpResult struct {
	resp []byte
	err  error
}

type pendingQuery struct {
	ch     chan udpResult
	origID uint16
}

type udpSocket struct {
	key       string
	addr      *net.UDPAddr
	conn      *net.UDPConn
	parent    *udpTransport
	mu        sync.Mutex
	pending   map[uint16]*pendingQuery
	closed    bool
	closeOnce sync.Once
}

type udpTransport struct {
	mu        sync.Mutex
	socks     map[string]*udpSocket
	protector Protector
	logf      Logger
	closed    bool
}

func newUDPTransport(protector Protector, logf Logger) *udpTransport {
	return &udpTransport{
		socks:     make(map[string]*udpSocket),
		protector: protector,
		logf:      logf,
	}
}

func (t *udpTransport) get(key string, addr *net.UDPAddr) (*udpSocket, error) {
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.closed {
		return nil, ErrClosed
	}
	if s := t.socks[key]; s != nil {
		if s.addr.IP.Equal(addr.IP) && s.addr.Port == addr.Port && s.addr.Zone == addr.Zone {
			return s, nil
		}
		delete(t.socks, key)
		s.close()
	}
	s, err := t.dial(key, addr)
	if err != nil {
		return nil, err
	}
	t.socks[key] = s
	go s.readLoop()
	return s, nil
}

func (t *udpTransport) dial(key string, addr *net.UDPAddr) (*udpSocket, error) {
	dialer := &net.Dialer{Timeout: 5 * time.Second}
	if t.protector != nil {
		protector := t.protector
		dialer.Control = func(network, address string, c syscall.RawConn) error {
			var protectErr error
			if err := c.Control(func(fd uintptr) {
				if !protector.Protect(int(fd)) {
					protectErr = errors.New("VpnService.protect failed")
				}
			}); err != nil {
				return err
			}
			return protectErr
		}
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	conn, err := dialer.DialContext(ctx, "udp", addr.String())
	if err != nil {
		return nil, fmt.Errorf("open resolver socket: %w", err)
	}
	udpConn, ok := conn.(*net.UDPConn)
	if !ok {
		_ = conn.Close()
		return nil, errors.New("resolver dial did not return a UDP socket")
	}
	// Larger socket buffers absorb bursts of DNS retransmissions on mobile links.
	_ = udpConn.SetReadBuffer(udpReadBufferSize)
	_ = udpConn.SetWriteBuffer(udpReadBufferSize)
	return &udpSocket{
		key:     key,
		addr:    addr,
		conn:    udpConn,
		parent:  t,
		pending: make(map[uint16]*pendingQuery),
	}, nil
}

// dropID closes and forgets the socket for a resolver ID. It is called on
// resolver removal, address change, import and pool shutdown.
func (t *udpTransport) dropID(key string) {
	t.mu.Lock()
	s := t.socks[key]
	delete(t.socks, key)
	t.mu.Unlock()
	if s != nil {
		s.close()
	}
}

func (t *udpTransport) closeAll() {
	t.mu.Lock()
	t.closed = true
	socks := make([]*udpSocket, 0, len(t.socks))
	for k, s := range t.socks {
		socks = append(socks, s)
		delete(t.socks, k)
	}
	t.mu.Unlock()
	for _, s := range socks {
		s.close()
	}
}

// invalidate removes s from the transport only if it is still the current socket.
func (t *udpTransport) invalidate(s *udpSocket) {
	t.mu.Lock()
	if t.socks[s.key] == s {
		delete(t.socks, s.key)
	}
	t.mu.Unlock()
}

func (s *udpSocket) readLoop() {
	buf := make([]byte, 65535)
	for {
		n, err := s.conn.Read(buf)
		if err != nil {
			s.failAll(err)
			s.parent.invalidate(s)
			return
		}
		if n < dnsHeaderLen || buf[2]&0x80 == 0 { // Not a DNS response.
			continue
		}
		id := binary.BigEndian.Uint16(buf[:2])
		s.mu.Lock()
		p := s.pending[id]
		if p != nil {
			delete(s.pending, id)
		}
		s.mu.Unlock()
		if p == nil {
			continue
		}
		resp := make([]byte, n)
		copy(resp, buf[:n])
		binary.BigEndian.PutUint16(resp[:2], p.origID)
		select {
		case p.ch <- udpResult{resp: resp}:
		default:
		}
	}
}

func (s *udpSocket) failAll(err error) {
	s.mu.Lock()
	s.closed = true
	pending := s.pending
	s.pending = make(map[uint16]*pendingQuery)
	s.mu.Unlock()
	for _, p := range pending {
		select {
		case p.ch <- udpResult{err: err}:
		default:
		}
	}
}

func (s *udpSocket) close() {
	s.closeOnce.Do(func() {
		s.mu.Lock()
		s.closed = true
		s.mu.Unlock()
		_ = s.conn.Close()
		s.failAll(net.ErrClosed)
	})
}

func removePending(s *udpSocket, id uint16, p *pendingQuery) {
	s.mu.Lock()
	if s.pending[id] == p {
		delete(s.pending, id)
	}
	s.mu.Unlock()
}

// register allocates a fresh DNS transaction ID and installs a pending entry.
// It returns a copy of query with that ID written into the first two bytes.
func (s *udpSocket) register(query []byte) ([]byte, uint16, *pendingQuery, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		return nil, 0, nil, net.ErrClosed
	}
	var id uint16
	var b [2]byte
	for {
		if _, err := rand.Read(b[:]); err != nil {
			return nil, 0, nil, fmt.Errorf("dns transaction id: %w", err)
		}
		id = binary.BigEndian.Uint16(b[:])
		if s.pending[id] == nil {
			break
		}
	}
	p := &pendingQuery{
		ch:     make(chan udpResult, 1),
		origID: binary.BigEndian.Uint16(query[:2]),
	}
	s.pending[id] = p
	out := make([]byte, len(query))
	copy(out, query)
	binary.BigEndian.PutUint16(out[:2], id)
	return out, id, p, nil
}

// exchange sends one DNS query on the resolver's shared UDP socket and waits
// for the response carrying the matching transaction ID.
func (t *udpTransport) exchange(ctx context.Context, key string, addr *net.UDPAddr, query []byte, timeout time.Duration) ([]byte, time.Duration, error) {
	if len(query) < dnsHeaderLen {
		return nil, 0, &failureError{kind: FailureProtocol, msg: "dns query shorter than header"}
	}
	s, err := t.get(key, addr)
	if err != nil {
		if errors.Is(err, ErrClosed) {
			return nil, 0, ErrClosed
		}
		return nil, 0, &failureError{kind: FailureNetwork, msg: err.Error()}
	}
	out, id, p, err := s.register(query)
	if err != nil {
		s.parent.invalidate(s)
		s.close()
		return nil, 0, &failureError{kind: FailureNetwork, msg: err.Error()}
	}
	start := time.Now()
	_ = s.conn.SetWriteDeadline(start.Add(timeout))
	if _, err := s.conn.Write(out); err != nil {
		removePending(s, id, p)
		s.parent.invalidate(s)
		s.close()
		return nil, 0, &failureError{kind: FailureNetwork, msg: fmt.Sprintf("write DNS query: %v", err)}
	}
	timer := time.NewTimer(timeout)
	defer timer.Stop()
	select {
	case res := <-p.ch:
		elapsed := time.Since(start)
		if elapsed < time.Millisecond {
			elapsed = time.Millisecond
		}
		if res.err != nil {
			if errors.Is(res.err, ErrClosed) || errors.Is(res.err, net.ErrClosed) {
				if ctx.Err() != nil {
					return nil, elapsed, ctx.Err()
				}
				return nil, elapsed, &failureError{kind: FailureNetwork, msg: res.err.Error()}
			}
			return nil, elapsed, res.err
		}
		return res.resp, elapsed, nil
	case <-timer.C:
		removePending(s, id, p)
		return nil, timeout, errQueryTimeout
	case <-ctx.Done():
		removePending(s, id, p)
		return nil, 0, ctx.Err()
	}
}

// ExchangeOptions controls a single logical DNS exchange.
type ExchangeOptions struct {
	// Zone is the DNS tunnel zone (for example "t.example.com"). Resolvers with
	// an empty DomainSuffix are eligible for every zone; otherwise the resolver
	// suffix must equal the zone or be a parent of it.
	Zone string
}

// ExchangeResult describes a successful DNS exchange.
type ExchangeResult struct {
	Response   []byte
	ResolverID string
	RTT        time.Duration
	Duplicated bool
}

func isFailureError(err error) (FailureKind, bool) {
	var fe *failureError
	if errors.As(err, &fe) {
		return fe.kind, true
	}
	if errors.Is(err, errQueryTimeout) {
		return FailureTimeout, true
	}
	return "", false
}

// classifyDNSResponse turns a DNS response into an attempt error when its
// RCODE is not NOERROR or it is truncated. DNSTT responses are expected to be
// NOERROR TXT answers; anything else is a resolver failure for tunnel traffic.
// Lookups (allowNXDomain) additionally accept NXDOMAIN as a healthy
// authoritative answer.
func classifyDNSResponse(resp []byte, allowNXDomain bool) error {
	if len(resp) < dnsHeaderLen {
		return &failureError{kind: FailureProtocol, msg: "short DNS response"}
	}
	if resp[2]&0x80 == 0 {
		return &failureError{kind: FailureProtocol, msg: "DNS packet is not a response"}
	}
	if resp[2]&0x02 != 0 {
		return &failureError{kind: FailureProtocol, msg: "truncated DNS response"}
	}
	switch rcode := resp[3] & 0x0f; rcode {
	case rcodeNoError:
		return nil
	case rcodeNXDomain:
		if allowNXDomain {
			return nil
		}
		return &failureError{kind: FailureProtocol, msg: "DNS RCODE 3"}
	case rcodeServfail:
		return &failureError{kind: FailureServfail, msg: "DNS SERVFAIL"}
	case rcodeRefused:
		return &failureError{kind: FailureRefused, msg: "DNS REFUSED"}
	default:
		return &failureError{kind: FailureProtocol, msg: fmt.Sprintf("DNS RCODE %d", rcode)}
	}
}

func (p *Pool) exchangeOn(ctx context.Context, id string, query []byte, timeout time.Duration, allowNXDomain bool) ([]byte, time.Duration, error) {
	p.mu.Lock()
	r := p.resolvers[id]
	var addr *net.UDPAddr
	closed := p.closed
	if r != nil {
		addr = r.udpAddr
	}
	p.mu.Unlock()
	if closed {
		return nil, 0, ErrClosed
	}
	if r == nil || addr == nil {
		return nil, 0, &failureError{kind: FailureNetwork, msg: "resolver removed"}
	}
	resp, rtt, err := p.transport.exchange(ctx, id, addr, query, timeout)
	if err != nil {
		return nil, rtt, err
	}
	if err := classifyDNSResponse(resp, allowNXDomain); err != nil {
		return nil, rtt, err
	}
	return resp, rtt, nil
}

type attemptResult struct {
	lease  Lease
	resp   []byte
	rtt    time.Duration
	err    error
	cancel bool
}

// Exchange performs one logical upstream DNS exchange. With duplication
// enabled and duplicate budget available, a second resolver is queried
// concurrently; the first NOERROR response wins and the loser is cancelled.
func (p *Pool) Exchange(ctx context.Context, query []byte, opts ExchangeOptions) (ExchangeResult, error) {
	if ctx == nil {
		ctx = context.Background()
	}
	if len(query) < dnsHeaderLen {
		return ExchangeResult{}, &failureError{kind: FailureProtocol, msg: "dns query shorter than header"}
	}
	if err := ctx.Err(); err != nil {
		return ExchangeResult{}, err
	}
	primary, err := p.AcquireRoute(opts.Zone)
	if err != nil {
		return ExchangeResult{}, err
	}
	leases := []Lease{primary}
	duplicated := false
	if !primary.Probe {
		p.mu.Lock()
		dupEnabled := p.settings.Duplication && !p.closed
		var secondary Lease
		var ok bool
		if dupEnabled {
			secondary, ok = p.acquireDuplicateLocked(primary.Zone, primary.ID)
		}
		p.mu.Unlock()
		if ok {
			leases = append(leases, secondary)
			duplicated = true
		}
	}

	timeout := time.Duration(p.Settings().QueryTimeoutMs) * time.Millisecond
	attemptCtx, cancel := context.WithCancel(ctx)
	results := make(chan attemptResult, len(leases))
	for _, lease := range leases {
		lease := lease
		go func() {
			resp, rtt, err := p.exchangeOn(attemptCtx, lease.ID, query, timeout, false)
			results <- attemptResult{lease: lease, resp: resp, rtt: rtt, err: err}
		}()
	}

	var winner *ExchangeResult
	var firstErr error
	for remaining := len(leases); remaining > 0; remaining-- {
		res := <-results
		if winner != nil {
			// A winner was already found and cancel() has been called; release the
			// loser without letting cancellation count as a resolver failure.
			p.Complete(res.lease, OutcomeCancel, 0, "")
			continue
		}
		if res.err == nil {
			p.Complete(res.lease, OutcomeSuccess, res.rtt, "")
			winner = &ExchangeResult{
				Response:   res.resp,
				ResolverID: res.lease.ID,
				RTT:        res.rtt,
				Duplicated: duplicated,
			}
			if len(leases) > 1 {
				cancel()
			}
			continue
		}
		if ctx.Err() != nil || errors.Is(res.err, context.Canceled) || errors.Is(res.err, context.DeadlineExceeded) && ctx.Err() != nil {
			p.Complete(res.lease, OutcomeCancel, 0, "")
			if firstErr == nil {
				firstErr = res.err
			}
			continue
		}
		kind, ok := isFailureError(res.err)
		if !ok {
			if errors.Is(res.err, ErrClosed) && p.isClosed() {
				p.Complete(res.lease, OutcomeCancel, 0, "")
				if firstErr == nil {
					firstErr = ErrClosed
				}
				continue
			}
			kind = FailureNetwork
		}
		p.Complete(res.lease, OutcomeFailure, 0, kind)
		if firstErr == nil {
			firstErr = fmt.Errorf("resolver %s: %w", res.lease.ID, res.err)
		}
	}
	cancel()
	if winner != nil {
		return *winner, nil
	}
	if firstErr == nil {
		if err := ctx.Err(); err != nil {
			return ExchangeResult{}, err
		}
		firstErr = ErrNoRoute
	}
	return ExchangeResult{}, firstErr
}

func (p *Pool) isClosed() bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.closed
}
