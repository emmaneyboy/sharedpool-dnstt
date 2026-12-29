package pool

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"net/netip"
	"strings"
	"sync"
	"testing"
)

type lookupAnswer struct {
	rrType uint16
	rdata  []byte
}

func aRecord(ip string) lookupAnswer {
	addr := netip.MustParseAddr(ip)
	if addr.Is4() {
		v := addr.As4()
		return lookupAnswer{rrType: 1, rdata: v[:]}
	}
	v := addr.As16()
	return lookupAnswer{rrType: 28, rdata: v[:]}
}

// parseQuestion extracts the QNAME, QTYPE and end offset of the question
// section from a DNS query built by buildLookupQuery. It never calls testing
// helpers so it is safe to use from the UDP server goroutine.
func parseQuestion(req []byte) (string, uint16, int, error) {
	off := 12
	var labels []string
	for {
		if off >= len(req) {
			return "", 0, 0, errors.New("question name out of bounds")
		}
		l := int(req[off])
		off++
		if l == 0 {
			break
		}
		if l > 63 || off+l > len(req) {
			return "", 0, 0, errors.New("bad question label")
		}
		labels = append(labels, string(req[off:off+l]))
		off += l
	}
	if off+4 > len(req) {
		return "", 0, 0, errors.New("question truncated")
	}
	qtype := binary.BigEndian.Uint16(req[off : off+2])
	return strings.Join(labels, "."), qtype, off + 4, nil
}

// lookupResponse builds a DNS answer for req with the given RCODE and answers.
// Answer names are compression pointers to the question name (0xc00c).
func lookupResponse(req []byte, rcode byte, answers []lookupAnswer) []byte {
	_, _, end, err := parseQuestion(req)
	if err != nil {
		return nil
	}
	resp := make([]byte, 12)
	copy(resp[0:2], req[0:2])
	resp[2] = 0x81
	resp[3] = 0x80 | (rcode & 0x0f)
	binary.BigEndian.PutUint16(resp[4:6], 1)
	binary.BigEndian.PutUint16(resp[6:8], uint16(len(answers)))
	resp = append(resp, req[12:end]...)
	for _, a := range answers {
		resp = append(resp, 0xc0, 0x0c)
		resp = binary.BigEndian.AppendUint16(resp, a.rrType)
		resp = binary.BigEndian.AppendUint16(resp, 1)
		resp = binary.BigEndian.AppendUint32(resp, 60)
		resp = binary.BigEndian.AppendUint16(resp, uint16(len(a.rdata)))
		resp = append(resp, a.rdata...)
	}
	return resp
}

func encodeDNSName(name string) []byte {
	var out []byte
	for _, lbl := range strings.Split(name, ".") {
		out = append(out, byte(len(lbl)))
		out = append(out, lbl...)
	}
	return append(out, 0)
}

func TestLookupIPResolvesViaSharedPool(t *testing.T) {
	type queryLog struct {
		name  string
		qtype uint16
	}
	var mu sync.Mutex
	var seen []queryLog

	server := startDNSServer(t, func(req []byte) []byte {
		name, qtype, _, perr := parseQuestion(req)
		if perr != nil {
			return nil
		}
		mu.Lock()
		seen = append(seen, queryLog{name, qtype})
		mu.Unlock()
		switch name {
		case "v4.test":
			if qtype == 1 {
				return lookupResponse(req, 0, []lookupAnswer{aRecord("93.184.216.34")})
			}
			return lookupResponse(req, 0, nil)
		case "v6.test":
			if qtype == 28 {
				return lookupResponse(req, 0, []lookupAnswer{aRecord("2001:db8::1")})
			}
			return lookupResponse(req, 0, nil)
		case "cname.test":
			if qtype == 1 {
				cname := encodeDNSName("target.test")
				return lookupResponse(req, 0, []lookupAnswer{{rrType: 5, rdata: cname}, aRecord("198.51.100.7")})
			}
			return lookupResponse(req, 0, nil)
		case "nx.test":
			return lookupResponse(req, 3, nil) // NXDOMAIN
		case "empty.test":
			return lookupResponse(req, 0, nil)
		default:
			return lookupResponse(req, 3, nil)
		}
	})

	s := testSettings()
	s.Strategy = StrategyAuto
	clock := newFakeClock()
	p, err := New(s, []ResolverConfig{{ID: "r", Addr: server.addr()}},
		WithClock(clock.Now), WithRand(constRand(0.5)))
	if err != nil {
		t.Fatal(err)
	}
	defer p.Close()
	ctx := context.Background()

	count := func() int {
		mu.Lock()
		defer mu.Unlock()
		return len(seen)
	}

	// IPv4 answer: one A query, no AAAA fallback.
	ip, err := p.LookupIP(ctx, "V4.Test.")
	if err != nil {
		t.Fatalf("LookupIP(v4.test): %v", err)
	}
	if ip.String() != "93.184.216.34" {
		t.Fatalf("v4.test -> %s", ip)
	}
	if count() != 1 {
		t.Fatalf("v4.test issued %d queries, want 1", count())
	}

	// A is NOERROR/empty, so LookupIP falls back to AAAA.
	ip, err = p.LookupIP(ctx, "v6.test")
	if err != nil {
		t.Fatalf("LookupIP(v6.test): %v", err)
	}
	if ip.String() != "2001:db8::1" {
		t.Fatalf("v6.test -> %s", ip)
	}
	if count() != 3 {
		t.Fatalf("v6.test total queries = %d, want 3", count())
	}

	// CNAME answers are skipped and the A record after them is parsed.
	ip, err = p.LookupIP(ctx, "cname.test")
	if err != nil {
		t.Fatalf("LookupIP(cname.test): %v", err)
	}
	if ip.String() != "198.51.100.7" {
		t.Fatalf("cname.test -> %s", ip)
	}

	// NXDOMAIN is an authoritative answer: it maps to ErrNoSuchHost and is not
	// held against resolver health.
	before := resolverSnap(t, p, "r")
	if _, err := p.LookupIP(ctx, "nx.test"); !errors.Is(err, ErrNoSuchHost) {
		t.Fatalf("LookupIP(nx.test) error = %v, want ErrNoSuchHost", err)
	}
	after := resolverSnap(t, p, "r")
	if after.State != string(StateHealthy) || after.Failures != 0 {
		t.Fatalf("NXDOMAIN hurt resolver health: %+v", after)
	}
	if after.Successes != before.Successes+1 {
		t.Fatalf("NXDOMAIN success count: before=%d after=%d", before.Successes, after.Successes)
	}

	// NOERROR with no A/AAAA records (both query types) ends in ErrNoSuchHost.
	nBefore := count()
	if _, err := p.LookupIP(ctx, "empty.test"); !errors.Is(err, ErrNoSuchHost) {
		t.Fatalf("LookupIP(empty.test) error = %v, want ErrNoSuchHost", err)
	}
	if got := count() - nBefore; got != 2 {
		t.Fatalf("empty.test issued %d queries, want 2 (A then AAAA)", got)
	}

	// IP literals never touch the network.
	nBefore = count()
	for _, lit := range []string{"192.0.2.9", "2001:db8::5", "::ffff:192.0.2.10"} {
		ip, err := p.LookupIP(ctx, lit)
		if err != nil {
			t.Fatalf("LookupIP(%q): %v", lit, err)
		}
		if ip.Is4In6() {
			t.Fatalf("LookupIP(%q) returned 4-in-6 address %s", lit, ip)
		}
		raw := netip.MustParseAddr(lit)
		if ip != raw.Unmap() {
			t.Fatalf("LookupIP(%q) = %s, want %s", lit, ip, raw.Unmap())
		}
	}
	if count() != nBefore {
		t.Fatalf("IP literal lookups issued %d DNS queries", count()-nBefore)
	}

	// Invalid hostnames are rejected before any query is sent.
	nBefore = count()
	for _, bad := range []string{"", "a..b", strings.Repeat("a", 64) + ".test", "bad host.test"} {
		if _, err := p.LookupIP(ctx, bad); err == nil {
			t.Fatalf("LookupIP(%q) succeeded, want error", bad)
		}
	}
	if count() != nBefore {
		t.Fatalf("invalid hostnames issued DNS queries")
	}
}

func TestLookupIPHonorsQueryConstruction(t *testing.T) {
	q, err := buildLookupQuery("example.test", 1)
	if err != nil {
		t.Fatal(err)
	}
	if binary.BigEndian.Uint16(q[4:6]) != 1 {
		t.Fatalf("QDCOUNT = %d", binary.BigEndian.Uint16(q[4:6]))
	}
	if binary.BigEndian.Uint16(q[10:12]) != 1 {
		t.Fatalf("ARCOUNT (EDNS0) = %d", binary.BigEndian.Uint16(q[10:12]))
	}
	name, qtype, end, perr := parseQuestion(q)
	if perr != nil {
		t.Fatalf("parseQuestion: %v", perr)
	}
	if name != "example.test" || qtype != 1 {
		t.Fatalf("question = %s/%d", name, qtype)
	}
	if end+11 != len(q) {
		t.Fatalf("EDNS0 OPT length = %d, want 11", len(q)-end)
	}
	// OPT RR: root name (1 byte), TYPE=41 (2 bytes), CLASS=UDP payload 1232.
	if q[end+2] != 41 || binary.BigEndian.Uint16(q[end+3:end+5]) != 1232 {
		t.Fatalf("OPT record malformed: % x", q[end:])
	}

	// If the resolver returns garbage, the answer parser reports a protocol
	// failure instead of panicking.
	truncatedAnswer := make([]byte, 12)
	binary.BigEndian.PutUint16(truncatedAnswer[6:8], 1) // ANCOUNT=1
	truncatedAnswer = append(truncatedAnswer, 0xc0, 0x0c) // truncated answer name
	missingQuestion := make([]byte, 12)
	binary.BigEndian.PutUint16(missingQuestion[4:6], 1) // QDCOUNT=1, no question bytes
	for i, msg := range [][]byte{
		{},
		missingQuestion,
		truncatedAnswer,
	} {
		if _, err := parseAddressAnswers(msg, 1); err == nil {
			t.Fatalf("case %d: expected parse error", i)
		} else {
			_ = fmt.Sprint(err)
		}
	}
}
