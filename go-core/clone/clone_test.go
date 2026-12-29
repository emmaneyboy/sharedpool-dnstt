package clone

import (
	"bytes"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/netip"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sharedpool/dnstt-android/go-core/pool"
	"github.com/sharedpool/dnstt-android/go-core/socks5"
	"github.com/sharedpool/dnstt-android/go-core/udpgw"
	"golang.org/x/crypto/ssh"
)

func testCloneConfig() Config {
	return Config{
		ID:        "c1",
		Name:      "Test Clone",
		Domain:    "t.example.com",
		PublicKey: strings.Repeat("ab", 32),
		SSH: SSHConfig{
			Addr:                 "127.0.0.1:2222",
			User:                 "tunnel",
			Password:             "secret",
			AllowInsecureHostKey: true,
		},
		UDPGW: UDPGWConfig{Host: "127.0.0.1", Port: 7300},
	}
}

func TestConfigNormalizeAndValidate(t *testing.T) {
	cfg := testCloneConfig()
	cfg.Domain = "  T.Example.COM. "
	cfg.PublicKey = "  " + strings.ToUpper(cfg.PublicKey) + "  "
	cfg.Name = ""
	cfg.UDPGW = UDPGWConfig{}
	cfg = cfg.Normalize()
	if cfg.Domain != "t.example.com" || cfg.PublicKey != strings.Repeat("ab", 32) {
		t.Fatalf("normalize domain/key: %q %q", cfg.Domain, cfg.PublicKey)
	}
	if cfg.Name != "c1" {
		t.Fatalf("empty name not defaulted to id: %q", cfg.Name)
	}
	if cfg.UDPGW.Host != DefaultUDPGWHost || cfg.UDPGW.Port != DefaultUDPGWPort {
		t.Fatalf("udpgw defaults not applied: %+v", cfg.UDPGW)
	}
	if cfg.SSH.TimeoutMs != DefaultSSHTimeoutMs {
		t.Fatalf("ssh timeout default = %d", cfg.SSH.TimeoutMs)
	}
	if err := cfg.Validate(); err != nil {
		t.Fatalf("valid config rejected: %v", err)
	}

	cases := []struct {
		name   string
		mutate func(*Config)
	}{
		{"missing id", func(c *Config) { c.ID = "" }},
		{"bad id chars", func(c *Config) { c.ID = "bad id!" }},
		{"missing domain", func(c *Config) { c.Domain = "" }},
		{"too long domain for tunnel", func(c *Config) { c.Domain = strings.Repeat("a", 60) + "." + strings.Repeat("b", 60) + "." + strings.Repeat("c", 60) + "." + strings.Repeat("d", 40) + ".example" }},
		{"short public key", func(c *Config) { c.PublicKey = "abcd" }},
		{"non-hex public key", func(c *Config) { c.PublicKey = strings.Repeat("zz", 32) }},
		{"ssh addr without port", func(c *Config) { c.SSH.Addr = "127.0.0.1" }},
		{"ssh missing user", func(c *Config) { c.SSH.User = "" }},
		{"ssh missing credentials", func(c *Config) { c.SSH.Password = "" }},
		{"ssh bad private key", func(c *Config) { c.SSH.PrivateKey = "not a key" }},
		{"host key not pinned", func(c *Config) { c.SSH.AllowInsecureHostKey = false }},
		{"bad fingerprint", func(c *Config) {
			c.SSH.AllowInsecureHostKey = false
			c.SSH.HostKeySHA256 = "SHA256:not-base64!!"
		}},
		{"bad authorized key", func(c *Config) {
			c.SSH.AllowInsecureHostKey = false
			c.SSH.HostKeyAuthorizedKey = "ssh-ed25519 notakey"
		}},
		{"udpgw port out of range", func(c *Config) { c.UDPGW.Port = 70000 }},
		{"ssh timeout too low", func(c *Config) { c.SSH.TimeoutMs = 50 }},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			c := testCloneConfig()
			tc.mutate(&c)
			c = c.Normalize()
			if err := c.Validate(); err == nil {
				t.Fatalf("expected validation error for %s", tc.name)
			}
		})
	}
}

func TestHostKeyPinning(t *testing.T) {
	pubA, _, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	pubB, _, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	keyA, err := ssh.NewPublicKey(pubA)
	if err != nil {
		t.Fatal(err)
	}
	keyB, err := ssh.NewPublicKey(pubB)
	if err != nil {
		t.Fatal(err)
	}
	remote := &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 22}

	// OpenSSH SHA256 base64 fingerprint (with and without the prefix).
	cfg := testCloneConfig()
	cfg.SSH.AllowInsecureHostKey = false
	cfg.SSH.HostKeySHA256 = ssh.FingerprintSHA256(keyA)
	sshCfg, err := buildSSHClientConfig(cfg)
	if err != nil {
		t.Fatalf("buildSSHClientConfig: %v", err)
	}
	if err := sshCfg.HostKeyCallback("host:22", remote, keyA); err != nil {
		t.Fatalf("pinned fingerprint rejected matching key: %v", err)
	}
	if err := sshCfg.HostKeyCallback("host:22", remote, keyB); err == nil {
		t.Fatal("pinned fingerprint accepted a different key")
	}

	// Colon-separated hex digest alternative.
	cfg.SSH.HostKeySHA256 = ""
	cfg.SSH.HostKeyAuthorizedKey = strings.TrimSpace(string(ssh.MarshalAuthorizedKey(keyA)))
	sshCfg, err = buildSSHClientConfig(cfg)
	if err != nil {
		t.Fatalf("buildSSHClientConfig(authorized key): %v", err)
	}
	if err := sshCfg.HostKeyCallback("host:22", remote, keyA); err != nil {
		t.Fatalf("pinned authorized key rejected matching key: %v", err)
	}
	if err := sshCfg.HostKeyCallback("host:22", remote, keyB); err == nil {
		t.Fatal("pinned authorized key accepted a different key")
	}

	// Explicit insecure mode accepts any key.
	cfg = testCloneConfig()
	sshCfg, err = buildSSHClientConfig(cfg)
	if err != nil {
		t.Fatal(err)
	}
	if err := sshCfg.HostKeyCallback("host:22", remote, keyB); err != nil {
		t.Fatalf("insecure mode rejected key: %v", err)
	}
}

func TestBackoffDelayBounded(t *testing.T) {
	prev := backoffDelay(0)
	if prev < time.Second || prev > time.Second+300*time.Millisecond {
		t.Fatalf("backoffDelay(0) = %s", prev)
	}
	for attempt := 0; attempt < 20; attempt++ {
		d := backoffDelay(attempt)
		if d < time.Second || d > 30*time.Second+300*time.Millisecond {
			t.Fatalf("backoffDelay(%d) = %s out of bounds", attempt, d)
		}
	}
	if d := backoffDelay(10); d < 30*time.Second {
		t.Fatalf("backoffDelay(10) = %s, want capped at ~30s", d)
	}
}

// ---- in-memory streams for the UDP bridge test ----

type pipeRW struct {
	r *io.PipeReader
	w *io.PipeWriter
}

func (p *pipeRW) Read(b []byte) (int, error)  { return p.r.Read(b) }
func (p *pipeRW) Write(b []byte) (int, error) { return p.w.Write(b) }
func (p *pipeRW) Close() error {
	_ = p.r.Close()
	return p.w.Close()
}

// newPipePair returns two connected ReadWriteClosers: bytes written to a are
// read from b and vice versa.
func newPipePair() (*pipeRW, *pipeRW) {
	ar, bw := io.Pipe()
	br, aw := io.Pipe()
	return &pipeRW{r: ar, w: aw}, &pipeRW{r: br, w: bw}
}

// ---- minimal upstream DNS server for domain->IP resolution ----

type testDNS struct {
	conn    *net.UDPConn
	queries atomic.Int64
}

func startTestDNS(t *testing.T, answer func(name string, qtype uint16) []byte) *testDNS {
	t.Helper()
	conn, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("listen udp: %v", err)
	}
	d := &testDNS{conn: conn}
	go func() {
		buf := make([]byte, 2048)
		for {
			n, addr, err := conn.ReadFromUDP(buf)
			if err != nil {
				return
			}
			d.queries.Add(1)
			req := append([]byte(nil), buf[:n]...)
			// Parse question.
			off := 12
			var labels []string
			ok := true
			for {
				if off >= len(req) {
					ok = false
					break
				}
				l := int(req[off])
				off++
				if l == 0 {
					break
				}
				if off+l > len(req) {
					ok = false
					break
				}
				labels = append(labels, string(req[off:off+l]))
				off += l
			}
			if !ok || off+4 > len(req) {
				continue
			}
			qtype := binary.BigEndian.Uint16(req[off : off+2])
			resp := answer(strings.Join(labels, "."), qtype)
			if resp == nil {
				continue
			}
			out := make([]byte, 12)
			copy(out[0:2], req[0:2])
			out[2] = 0x81
			out[3] = 0x80
			binary.BigEndian.PutUint16(out[4:6], 1)
			out = append(out, req[12:off+4]...)
			if resp != nil {
				binary.BigEndian.PutUint16(out[6:8], 1)
				out = append(out, 0xc0, 0x0c, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4)
				out = append(out, resp...)
			}
			_, _ = conn.WriteToUDP(out, addr)
		}
	}()
	t.Cleanup(func() { _ = conn.Close() })
	return d
}

func (d *testDNS) addr() string { return d.conn.LocalAddr().String() }

func newCloneTestPool(t *testing.T, dns *testDNS, settings pool.Settings) *pool.Pool {
	t.Helper()
	p, err := pool.New(settings, []pool.ResolverConfig{{ID: "dns", Addr: dns.addr()}})
	if err != nil {
		t.Fatalf("pool.New: %v", err)
	}
	t.Cleanup(func() { _ = p.Close() })
	return p
}

func waitForCondition(t *testing.T, timeout time.Duration, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for %s", what)
}

// TestBridgeUDPHEVRoundTrip exercises the clone's HEV UDP-in-TCP <-> badvpn
// udpgw bridge over in-memory streams: domain destinations resolved via the
// shared pool, IP destinations forwarded untouched, conid multiplexing, and
// reply frames translated back to HEV frames with counters updated.
func TestBridgeUDPHEVRoundTrip(t *testing.T) {
	dns := startTestDNS(t, func(name string, qtype uint16) []byte {
		if name == "v4.test" && qtype == 1 {
			return []byte{93, 184, 216, 34}
		}
		return nil
	})
	s := pool.DefaultSettings()
	p := newCloneTestPool(t, dns, s)

	cfg := testCloneConfig()
	cfg = cfg.Normalize()
	c, err := New(cfg, p, nil)
	if err != nil {
		t.Fatalf("clone.New: %v", err)
	}
	defer c.Stop()

	clientConn, bridgeConn := net.Pipe()
	bridgeStream, serverStream := newPipePair()
	done := make(chan struct{})
	// Read before the bridge starts, or the bridge may already have bumped it.
	seedConID := c.conidSeq.Load()
	go func() {
		defer close(done)
		c.bridgeUDP(bridgeConn, bridgeStream, cfg)
	}()
	defer func() {
		_ = clientConn.Close()
		_ = serverStream.Close()
		select {
		case <-done:
		case <-time.After(2 * time.Second):
			t.Error("bridgeUDP did not exit")
		}
	}()

	exchange := func(dest socks5.Addr, query, answer string) socks5.Frame {
		t.Helper()
		if err := socks5.WriteFrame(clientConn, socks5.Frame{Dest: dest, Payload: []byte(query)}); err != nil {
			t.Fatalf("write HEV frame: %v", err)
		}
		pkt, err := udpgw.ReadPacket(serverStream)
		if err != nil {
			t.Fatalf("read udpgw packet: %v", err)
		}
		if string(pkt.Payload) != query {
			t.Fatalf("udpgw payload = %q, want %q", pkt.Payload, query)
		}
		if pkt.Flags&udpgw.FlagIPv6 != 0 {
			t.Fatalf("unexpected IPv6 flag for %v", pkt.Addr)
		}
		if err := udpgw.WritePacket(serverStream, udpgw.Packet{ConnID: pkt.ConnID, Addr: pkt.Addr, Payload: []byte(answer)}); err != nil {
			t.Fatalf("write udpgw reply: %v", err)
		}
		rep, err := socks5.ReadFrame(clientConn)
		if err != nil {
			t.Fatalf("read HEV reply: %v", err)
		}
		if string(rep.Payload) != answer {
			t.Fatalf("HEV payload = %q, want %q", rep.Payload, answer)
		}
		rep.Dest.Host = pkt.Addr.Addr().String()
		return socks5.Frame{Dest: rep.Dest, Payload: []byte(query + "|" + strings.Join([]string{pkt.Addr.String()}, "") + "|" + string(rep.Payload))}
	}

	domainDest := socks5.Addr{Atyp: socks5.AtypDomain, Host: "v4.test", Port: 5353}
	got1 := exchange(domainDest, "query-1", "answer-1")
	if got1.Dest.Port != 5353 {
		t.Fatalf("reply port = %d, want 5353", got1.Dest.Port)
	}
	// bridgeUDP allocates exactly one udpgw conversation id for its session.
	if cid := c.conidSeq.Load(); cid != seedConID+1 {
		t.Fatalf("conidSeq = %d after bridge start, want %d", cid, seedConID+1)
	}

	// Second datagram to the same domain reuses the cached resolution and conid.
	got2 := exchange(domainDest, "query-2", "answer-2")
	if !strings.Contains(string(got2.Payload), "93.184.216.34:5353") {
		t.Fatalf("domain reply address = %q", got2.Payload)
	}
	if dns.queries.Load() != 1 {
		t.Fatalf("DNS queries for cached domain = %d, want 1", dns.queries.Load())
	}
	if cid := c.conidSeq.Load(); cid != seedConID+1 {
		t.Fatalf("bridge session changed conid: %d", cid)
	}

	// An IP-literal destination is forwarded without any DNS lookup.
	ipDest := socks5.Addr{Atyp: socks5.AtypIPv4, Host: "8.8.8.8", Port: 53}
	got3 := exchange(ipDest, "ip-query", "ip-answer")
	if !strings.Contains(string(got3.Payload), "8.8.8.8:53") {
		t.Fatalf("ip reply address = %q", got3.Payload)
	}
	if dns.queries.Load() != 1 {
		t.Fatalf("IP destination triggered DNS lookups: %d", dns.queries.Load())
	}

	// Counters: tx = payload bytes sent to udpgw, rx = payload bytes received.
	const wantTx = len("query-1") + len("query-2") + len("ip-query")
	const wantRx = len("answer-1") + len("answer-2") + len("ip-answer")
	waitForCondition(t, 2*time.Second, "bridge counters", func() bool {
		st := c.Status()
		return st.TxBytes == uint64(wantTx) && st.RxBytes == uint64(wantRx)
	})
	// bridgeUDP owns the stream accounting for the UDP session it serves.
	if st := c.Status(); st.ActiveStreams != 1 {
		t.Fatalf("active streams during bridge session = %d, want 1", st.ActiveStreams)
	}

	// Ending the client side must tear the bridge down and release the stream.
	_ = clientConn.Close()
	_ = serverStream.Close()
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("bridgeUDP did not exit")
	}
	waitForCondition(t, 2*time.Second, "active stream released", func() bool {
		return c.Status().ActiveStreams == 0
	})
}

func TestUDPDestinationResolutionAndCache(t *testing.T) {
	dns := startTestDNS(t, func(name string, qtype uint16) []byte {
		if name == "v4.test" && qtype == 1 {
			return []byte{93, 184, 216, 34}
		}
		return nil
	})
	s := pool.DefaultSettings()
	s.QueryTimeoutMs = 120
	s.TimeoutThreshold = 5
	s.FailureThreshold = 5
	p := newCloneTestPool(t, dns, s)

	cfg := testCloneConfig().Normalize()
	c, err := New(cfg, p, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Stop()

	// IP literal destinations pass through unchanged.
	ap, err := c.udpDestination(cfg, socks5.Addr{Atyp: socks5.AtypIPv4, Host: "1.2.3.4", Port: 443})
	if err != nil || ap.String() != "1.2.3.4:443" {
		t.Fatalf("ipv4 destination = %v, %v", ap, err)
	}
	ap, err = c.udpDestination(cfg, socks5.Addr{Atyp: socks5.AtypIPv6, Host: "2001:db8::1", Port: 53})
	if err != nil || ap.String() != "[2001:db8::1]:53" {
		t.Fatalf("ipv6 destination = %v, %v", ap, err)
	}

	// Domain destinations are resolved through the pool and cached.
	dom := socks5.Addr{Atyp: socks5.AtypDomain, Host: "v4.test", Port: 5353}
	ap, err = c.udpDestination(cfg, dom)
	if err != nil || ap != netip.MustParseAddrPort("93.184.216.34:5353") {
		t.Fatalf("domain destination = %v, %v", ap, err)
	}
	if _, err := c.udpDestination(cfg, dom); err != nil {
		t.Fatalf("cached domain destination: %v", err)
	}
	if got := dns.queries.Load(); got != 1 {
		t.Fatalf("resolution queries = %d, want 1 (cached)", got)
	}

	// Failed resolutions are negative-cached briefly: no extra DNS traffic.
	bad := socks5.Addr{Atyp: socks5.AtypDomain, Host: "dead.test", Port: 53}
	if _, err := c.udpDestination(cfg, bad); err == nil {
		t.Fatal("expected resolution failure for unanswered domain")
	}
	afterFirst := dns.queries.Load()
	if _, err := c.udpDestination(cfg, bad); err == nil {
		t.Fatal("expected cached resolution failure")
	}
	if got := dns.queries.Load(); got != afterFirst {
		t.Fatalf("negative cache miss: queries %d -> %d", afterFirst, got)
	}

	// Disabling domain resolution rejects domain destinations outright.
	noResolve := cfg
	noResolve.UDPGW.DisableDomainResolve = true
	before := dns.queries.Load()
	if _, err := c.udpDestination(noResolve, dom); err == nil {
		t.Fatal("expected domain destination to be rejected with DisableDomainResolve")
	}
	if dns.queries.Load() != before {
		t.Fatal("DisableDomainResolve still triggered a DNS query")
	}

	// Malformed destinations are rejected.
	if _, err := c.udpDestination(cfg, socks5.Addr{Atyp: socks5.AtypIPv4, Host: "1.2.3.4", Port: 0}); err == nil {
		t.Fatal("expected port 0 to be rejected")
	}
	if _, err := c.udpDestination(cfg, socks5.Addr{Atyp: 0x09, Host: "x", Port: 53}); err == nil {
		t.Fatal("expected unsupported ATYP to be rejected")
	}
}

func TestDirectTCPIPPayloadEncoding(t *testing.T) {
	payload := directTCPIPPayload("example.com", 8080)
	r := bytes.NewReader(payload)
	readString := func() string {
		var n uint32
		if err := binary.Read(r, binary.BigEndian, &n); err != nil {
			t.Fatalf("read string length: %v", err)
		}
		b := make([]byte, n)
		if _, err := io.ReadFull(r, b); err != nil {
			t.Fatalf("read string: %v", err)
		}
		return string(b)
	}
	readUint32 := func() uint32 {
		var v uint32
		if err := binary.Read(r, binary.BigEndian, &v); err != nil {
			t.Fatalf("read uint32: %v", err)
		}
		return v
	}
	if host := readString(); host != "example.com" {
		t.Fatalf("destination host = %q", host)
	}
	if port := readUint32(); port != 8080 {
		t.Fatalf("destination port = %d", port)
	}
	if orig := readString(); orig != "127.0.0.1" {
		t.Fatalf("originator address = %q", orig)
	}
	if port := readUint32(); port != 0 {
		t.Fatalf("originator port = %d", port)
	}
	if r.Len() != 0 {
		t.Fatalf("trailing bytes in direct-tcpip payload: %d", r.Len())
	}
}

func TestManagerLiveCRUDKeepsHealthySiblings(t *testing.T) {
	dns := startTestDNS(t, func(name string, qtype uint16) []byte { return nil })
	s := pool.DefaultSettings()
	p := newCloneTestPool(t, dns, s)
	reg := &recordingRegistry{}
	mgr := NewManager(p, reg, nil)
	defer mgr.StopAll()

	cfg := testCloneConfig()
	cfg.ID = "" // generated
	cfg2 := testCloneConfig()
	cfg2.ID = "clone-b"
	cfg2.Domain = "b.example.com"

	a, err := mgr.Upsert(cfg)
	if err != nil {
		t.Fatalf("Upsert new clone: %v", err)
	}
	if a.ID == "" || len(reg.upserts) != 1 {
		t.Fatalf("upsert result id=%q registry=%v", a.ID, reg.upserts)
	}
	if _, err := mgr.Upsert(cfg2); err != nil {
		t.Fatalf("Upsert second clone: %v", err)
	}
	if !reg.has(cfg2.ID) {
		t.Fatalf("second clone upstream not registered: %+v", reg)
	}

	// Renaming only must not restart the clone or change its upstream address.
	before := reg.addrOf(cfg2.ID)
	renamed := cfg2
	renamed.Name = "Renamed"
	if _, err := mgr.Upsert(renamed); err != nil {
		t.Fatalf("rename clone: %v", err)
	}
	if after := reg.addrOf(cfg2.ID); after != before {
		t.Fatalf("rename restarted clone listener: %q -> %q", before, after)
	}

	// Removing one clone only removes that clone's upstream.
	if err := mgr.Remove(cfg2.ID); err != nil {
		t.Fatal(err)
	}
	if reg.has(cfg2.ID) {
		t.Fatal("removed clone upstream still registered")
	}
	if !reg.has(a.ID) {
		t.Fatal("sibling clone upstream was removed")
	}
	if mgr.Count() != 1 {
		t.Fatalf("manager count = %d, want 1", mgr.Count())
	}
	if err := mgr.Remove("does-not-exist"); err == nil {
		t.Fatal("expected removing unknown clone to fail")
	}
	statuses := mgr.Statuses()
	if len(statuses) != 1 || statuses[0].ID != a.ID {
		t.Fatalf("statuses = %+v", statuses)
	}

	// Invalid configs are rejected without touching existing clones.
	bad := testCloneConfig()
	bad.Domain = ""
	if _, err := mgr.Upsert(bad); err == nil {
		t.Fatal("expected invalid clone config to be rejected")
	}

	mgr.StopAll()
	if len(reg.upserts) != 0 {
		t.Fatalf("StopAll left upstreams registered: %+v", reg.upserts)
	}
	if _, err := mgr.Upsert(testCloneConfig()); err == nil {
		t.Fatal("expected Upsert after StopAll to fail")
	}
}

type recordingRegistry struct {
	upserts map[string]string
	count   int
}

func (r *recordingRegistry) init() {
	if r.upserts == nil {
		r.upserts = make(map[string]string)
	}
}

func (r *recordingRegistry) UpsertUpstream(id, addr string) {
	r.init()
	r.upserts[id] = addr
	r.count++
}

func (r *recordingRegistry) RemoveUpstream(id string) {
	r.init()
	delete(r.upserts, id)
}

func (r *recordingRegistry) has(id string) bool {
	r.init()
	_, ok := r.upserts[id]
	return ok
}

func (r *recordingRegistry) addrOf(id string) string {
	r.init()
	return r.upserts[id]
}

var _ = errors.Is
