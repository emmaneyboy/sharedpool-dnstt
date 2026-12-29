package pool

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"fmt"
	"net/netip"
	"strings"
	"time"
	"unicode"
)

// ErrNoSuchHost is returned by LookupIP when the resolver answers with
// NXDOMAIN or with no A/AAAA records.
var ErrNoSuchHost = errors.New("pool: no such host")

func buildLookupQuery(host string, qtype uint16) ([]byte, error) {
	if host == "" || len(host) > 253 {
		return nil, fmt.Errorf("pool: invalid hostname %q", host)
	}
	buf := make([]byte, 12, 512)
	if _, err := rand.Read(buf[:2]); err != nil {
		return nil, err
	}
	binary.BigEndian.PutUint16(buf[2:4], 0x0100) // RD=1
	binary.BigEndian.PutUint16(buf[4:6], 1)      // QDCOUNT
	binary.BigEndian.PutUint16(buf[10:12], 1)    // ARCOUNT (EDNS0)
	for _, label := range strings.Split(host, ".") {
		if len(label) == 0 || len(label) > 63 {
			return nil, fmt.Errorf("pool: invalid hostname label in %q", host)
		}
		buf = append(buf, byte(len(label)))
		buf = append(buf, label...)
	}
	buf = append(buf, 0)
	buf = binary.BigEndian.AppendUint16(buf, qtype)
	buf = binary.BigEndian.AppendUint16(buf, 1) // IN
	// EDNS(0) OPT pseudo-RR: root name, TYPE=41, UDP payload size 1232.
	buf = append(buf, 0, 0, 41, 0x04, 0xd0, 0, 0, 0, 0, 0, 0)
	return buf, nil
}

// skipDNSName advances past a possibly-compressed DNS name starting at off.
func skipDNSName(msg []byte, off int) (int, error) {
	for {
		if off >= len(msg) {
			return 0, errors.New("dns name out of bounds")
		}
		l := int(msg[off])
		if l == 0 {
			return off + 1, nil
		}
		switch l & 0xc0 {
		case 0xc0:
			if off+2 > len(msg) {
				return 0, errors.New("dns compression pointer out of bounds")
			}
			return off + 2, nil
		case 0x00:
			off += 1 + l
		default:
			return 0, errors.New("unsupported dns label type")
		}
	}
}

func parseAddressAnswers(msg []byte, qtype uint16) ([]netip.Addr, error) {
	if len(msg) < 12 {
		return nil, errors.New("short dns response")
	}
	qd := int(binary.BigEndian.Uint16(msg[4:6]))
	an := int(binary.BigEndian.Uint16(msg[6:8]))
	off := 12
	var err error
	for i := 0; i < qd; i++ {
		if off, err = skipDNSName(msg, off); err != nil {
			return nil, err
		}
		if off+4 > len(msg) {
			return nil, errors.New("short dns question")
		}
		off += 4
	}
	var out []netip.Addr
	for i := 0; i < an; i++ {
		if off, err = skipDNSName(msg, off); err != nil {
			return nil, err
		}
		if off+10 > len(msg) {
			return nil, errors.New("short dns answer")
		}
		rrType := binary.BigEndian.Uint16(msg[off : off+2])
		rrClass := binary.BigEndian.Uint16(msg[off+2 : off+4])
		rdlen := int(binary.BigEndian.Uint16(msg[off+8 : off+10]))
		off += 10
		if off+rdlen > len(msg) {
			return nil, errors.New("short dns rdata")
		}
		if rrClass == 1 && rrType == qtype {
			switch {
			case qtype == 1 && rdlen == 4:
				var a [4]byte
				copy(a[:], msg[off:off+4])
				out = append(out, netip.AddrFrom4(a))
			case qtype == 28 && rdlen == 16:
				var a [16]byte
				copy(a[:], msg[off:off+16])
				out = append(out, netip.AddrFrom16(a))
			}
		}
		off += rdlen
	}
	return out, nil
}

// LookupIP resolves host (a domain name or IP literal) to an address using the
// shared resolver pool. It is used by the UDP-over-TCP path: HEV's mapdns turns
// UDP destinations into domain names, while badvpn udpgw requires IP addresses.
// NXDOMAIN is a valid DNS answer and is not held against resolver health.
func (p *Pool) LookupIP(ctx context.Context, host string) (netip.Addr, error) {
	if ctx == nil {
		ctx = context.Background()
	}
	host = strings.TrimSuffix(strings.ToLower(strings.TrimSpace(host)), ".")
	if ip, err := netip.ParseAddr(host); err == nil {
		return ip.Unmap(), nil
	}
	if host == "" || len(host) > 253 || strings.IndexFunc(host, func(r rune) bool {
		return unicode.IsSpace(r) || unicode.IsControl(r) || r == '/'
	}) >= 0 {
		return netip.Addr{}, fmt.Errorf("pool: invalid hostname %q", host)
	}
	var lastErr error
	for _, qtype := range []uint16{1, 28} {
		if err := ctx.Err(); err != nil {
			return netip.Addr{}, err
		}
		addrs, err := p.lookupType(ctx, host, qtype)
		if err != nil {
			if errors.Is(err, ErrNoSuchHost) {
				return netip.Addr{}, err
			}
			lastErr = err
			if errors.Is(err, ErrNoRoute) || errors.Is(err, ErrClosed) {
				return netip.Addr{}, err
			}
			continue
		}
		if len(addrs) > 0 {
			return addrs[0], nil
		}
		lastErr = ErrNoSuchHost
	}
	if lastErr == nil {
		lastErr = ErrNoSuchHost
	}
	return netip.Addr{}, lastErr
}

func (p *Pool) lookupType(ctx context.Context, host string, qtype uint16) ([]netip.Addr, error) {
	query, err := buildLookupQuery(host, qtype)
	if err != nil {
		return nil, err
	}
	lease, err := p.AcquireRoute("")
	if err != nil {
		return nil, err
	}
	timeout := time.Duration(p.Settings().QueryTimeoutMs) * time.Millisecond
	// NXDOMAIN is a valid authoritative lookup answer, not a resolver failure.
	resp, rtt, err := p.exchangeOn(ctx, lease.ID, query, timeout, true)
	if err != nil {
		if kind, ok := isFailureError(err); ok {
			p.Complete(lease, OutcomeFailure, 0, kind)
		} else if errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded) {
			p.Complete(lease, OutcomeCancel, 0, "")
		} else {
			p.Complete(lease, OutcomeFailure, 0, FailureNetwork)
		}
		return nil, err
	}
	switch rcode := resp[3] & 0x0f; rcode {
	case rcodeNoError:
		addrs, perr := parseAddressAnswers(resp, qtype)
		if perr != nil {
			p.Complete(lease, OutcomeFailure, 0, FailureProtocol)
			return nil, perr
		}
		p.Complete(lease, OutcomeSuccess, rtt, "")
		return addrs, nil
	case 3: // NXDOMAIN: authoritative answer, resolver is healthy.
		p.Complete(lease, OutcomeSuccess, rtt, "")
		return nil, ErrNoSuchHost
	case rcodeServfail:
		p.Complete(lease, OutcomeFailure, 0, FailureServfail)
		return nil, &failureError{kind: FailureServfail, msg: "DNS SERVFAIL during lookup"}
	case rcodeRefused:
		p.Complete(lease, OutcomeFailure, 0, FailureRefused)
		return nil, &failureError{kind: FailureRefused, msg: "DNS REFUSED during lookup"}
	default:
		p.Complete(lease, OutcomeCancel, 0, "")
		return nil, fmt.Errorf("pool: lookup %s: DNS RCODE %d", host, rcode)
	}
}
