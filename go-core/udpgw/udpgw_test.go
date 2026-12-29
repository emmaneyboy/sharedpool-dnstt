package udpgw

import (
	"bytes"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/netip"
	"testing"
	"time"
)

func TestEncodeIPv4WireLayout(t *testing.T) {
	addr := netip.MustParseAddrPort("1.2.3.4:443")
	wire, err := Encode(Packet{ConnID: 0x1234, Addr: addr, Payload: []byte("abc")})
	if err != nil {
		t.Fatal(err)
	}
	// Length prefix is little-endian and counts the body only.
	if got := binary.LittleEndian.Uint16(wire[:2]); got != uint16(3+6+3) {
		t.Fatalf("length prefix = %d, want 12", got)
	}
	// conid is little-endian.
	if wire[2] != 0 || wire[3] != 0x34 || wire[4] != 0x12 {
		t.Fatalf("unexpected header bytes: % x", wire[:5])
	}
	// IP is network order, port is big-endian.
	want := []byte{1, 2, 3, 4, 0x01, 0xbb, 'a', 'b', 'c'}
	if !bytes.Equal(wire[5:], want) {
		t.Fatalf("address/payload = % x, want % x", wire[5:], want)
	}
}

func TestEncodeIPv6AndRoundTrip(t *testing.T) {
	addr := netip.MustParseAddrPort("[2001:db8::1]:5353")
	wire, err := Encode(Packet{Flags: FlagRebind, ConnID: 0xabcd, Addr: addr, Payload: []byte{9, 8, 7}})
	if err != nil {
		t.Fatal(err)
	}
	bodyLen := int(binary.LittleEndian.Uint16(wire[:2]))
	if bodyLen != len(wire)-2 {
		t.Fatalf("body length %d != %d", bodyLen, len(wire)-2)
	}
	if wire[2]&FlagIPv6 == 0 || wire[2]&FlagRebind == 0 {
		t.Fatalf("flags = %#x, want REBIND|IPV6", wire[2])
	}
	// conid little-endian: 0xabcd -> cd ab
	if wire[3] != 0xcd || wire[4] != 0xab {
		t.Fatalf("conid bytes = % x", wire[3:5])
	}
	p, err := ReadPacket(bytes.NewReader(wire))
	if err != nil {
		t.Fatal(err)
	}
	if p.ConnID != 0xabcd || p.Addr != addr || !bytes.Equal(p.Payload, []byte{9, 8, 7}) || p.Flags != FlagRebind|FlagIPv6 {
		t.Fatalf("round trip mismatch: %+v", p)
	}
}

func TestKeepaliveEncoding(t *testing.T) {
	wire, err := Encode(Packet{Flags: FlagKeepalive, ConnID: 0xbeef})
	if err != nil {
		t.Fatal(err)
	}
	if len(wire) != 5 {
		t.Fatalf("keepalive length = %d, want 5", len(wire))
	}
	if binary.LittleEndian.Uint16(wire[:2]) != 3 || wire[2] != FlagKeepalive {
		t.Fatalf("bad keepalive bytes % x", wire)
	}
	p, err := ReadPacket(bytes.NewReader(wire))
	if err != nil || p.Flags != FlagKeepalive || p.ConnID != 0xbeef {
		t.Fatalf("keepalive decode = %+v, %v", p, err)
	}
}

func TestDecodeRejectsTruncated(t *testing.T) {
	cases := [][]byte{
		{},
		{0, 0},
		{0x10, 0, 1, 2},             // ipv4 without address
		{FlagIPv6, 0, 0, 1, 2, 3},    // ipv6 without address
	}
	for i, c := range cases {
		if _, err := ReadPacket(bytes.NewReader(c)); err == nil {
			t.Fatalf("case %d: expected error", i)
		}
	}
	if _, err := Decode([]byte{0, 0, 0, 1, 2, 3, 4, 0, 0}); err == nil {
		t.Fatal("expected zero port to be rejected")
	}
	if _, err := Encode(Packet{Addr: netip.MustParseAddrPort("1.2.3.4:1"), Payload: make([]byte, MaxPayloadSize+1)}); !errors.Is(err, ErrTooLarge) {
		t.Fatalf("expected ErrTooLarge, got %v", err)
	}
}

type pipeStream struct {
	r *io.PipeReader
	w *io.PipeWriter
}

func (p *pipeStream) Read(b []byte) (int, error)  { return p.r.Read(b) }
func (p *pipeStream) Write(b []byte) (int, error) { return p.w.Write(b) }
func (p *pipeStream) Close() error {
	_ = p.r.Close()
	return p.w.Close()
}

// tcpPipe returns a connected, OS-buffered duplex byte stream pair. Unlike
// io.Pipe or net.Pipe it does not block writers until the peer reads, which
// lets the test enqueue requests before consuming them.
func tcpPipe(t *testing.T) (net.Conn, net.Conn) {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("tcpPipe listen: %v", err)
	}
	defer ln.Close()
	accepted := make(chan net.Conn, 1)
	go func() {
		c, err := ln.Accept()
		if err != nil {
			accepted <- nil
			return
		}
		accepted <- c
	}()
	client, err := net.Dial("tcp", ln.Addr().String())
	if err != nil {
		t.Fatalf("tcpPipe dial: %v", err)
	}
	server := <-accepted
	if server == nil {
		_ = client.Close()
		t.Fatal("tcpPipe accept failed")
	}
	t.Cleanup(func() {
		_ = client.Close()
		_ = server.Close()
	})
	return client, server
}

// TestSessionMultiplexes checks conid allocation and that server responses are
// routed back to the originating address.
func TestSessionMultiplexes(t *testing.T) {
	clientSide, serverSide := tcpPipe(t)
	sess := NewSession(clientSide, 7)
	defer sess.Close()

	got := make(chan struct {
		addr netip.AddrPort
		data string
	}, 4)
	closed := make(chan error, 1)
	sess.SetHandlers(func(addr netip.AddrPort, payload []byte) {
		got <- struct {
			addr netip.AddrPort
			data string
		}{addr, string(payload)}
	}, func(err error) { closed <- err })
	sess.Start()

	a1 := netip.MustParseAddrPort("8.8.8.8:53")
	a2 := netip.MustParseAddrPort("[2001:4860:4860::8888]:53")
	if err := sess.Send(a1, []byte("one")); err != nil {
		t.Fatal(err)
	}
	if err := sess.Send(a2, []byte("two")); err != nil {
		t.Fatal(err)
	}
	if err := sess.Send(a1, []byte("three")); err != nil {
		t.Fatal(err)
	}

	read := func() Packet {
		p, err := ReadPacket(serverSide)
		if err != nil {
			t.Fatal(err)
		}
		return p
	}
	p1 := read()
	if p1.ConnID != 7 || p1.Addr != a1 || string(p1.Payload) != "one" {
		t.Fatalf("p1 = %+v", p1)
	}
	p2 := read()
	if p2.ConnID != 8 || p2.Addr != a2 || string(p2.Payload) != "two" || p2.Flags&FlagIPv6 == 0 {
		t.Fatalf("p2 = %+v", p2)
	}
	p3 := read()
	if p3.ConnID != 7 || p3.Addr != a1 || string(p3.Payload) != "three" {
		t.Fatalf("p3 = %+v", p3)
	}

	// Server replies on the second connection ID; it must be delivered to a2.
	if err := WritePacket(serverSide, Packet{ConnID: 8, Addr: a2, Payload: []byte("reply")}); err != nil {
		t.Fatal(err)
	}
	// Responses for unknown conids are dropped without affecting the session.
	if err := WritePacket(serverSide, Packet{ConnID: 999, Addr: a1, Payload: []byte("stale")}); err != nil {
		t.Fatal(err)
	}
	if err := WritePacket(serverSide, Packet{ConnID: 7, Addr: a1, Payload: []byte("ok")}); err != nil {
		t.Fatal(err)
	}
	for _, want := range []struct {
		addr netip.AddrPort
		data string
	}{{a2, "reply"}, {a1, "ok"}} {
		select {
		case m := <-got:
			if m.addr != want.addr || m.data != want.data {
				t.Fatalf("got %+v, want %+v", m, want)
			}
		case <-time.After(2 * time.Second):
			t.Fatal("timed out waiting for datagram")
		}
	}
	_ = serverSide.Close()
	select {
	case <-closed:
	case <-time.After(2 * time.Second):
		t.Fatal("session did not close")
	}
}

func TestSessionKeepalive(t *testing.T) {
	var buf bytes.Buffer
	sess := NewSession(&memStream{buf: &buf}, 1)
	if err := sess.SendKeepalive(); err != nil {
		t.Fatal(err)
	}
	wire := buf.Bytes()
	if len(wire) != 5 || wire[2] != FlagKeepalive {
		t.Fatalf("unexpected keepalive wire % x", wire)
	}
}

type memStream struct{ buf *bytes.Buffer }

func (m *memStream) Read(b []byte) (int, error)  { return 0, io.EOF }
func (m *memStream) Write(b []byte) (int, error) { return m.buf.Write(b) }
func (m *memStream) Close() error                { return nil }
