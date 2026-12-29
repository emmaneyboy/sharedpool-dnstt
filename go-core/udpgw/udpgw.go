// Package udpgw implements the badvpn UDP Gateway wire protocol used to carry
// UDP datagrams over a TCP stream (typically tunneled through SSH).
//
// Wire format (compatible with badvpn's protocol/udpgw_proto.h and
// protocol/packetproto.h):
//
//	PacketProto frame:  uint16 length (little-endian) of everything below
//	udpgw header:       uint8 flags, uint16 conid (little-endian)
//	address (non-keepalive): IPv4 4 bytes or IPv6 16 bytes in network order,
//	                         followed by uint16 port (big-endian)
//	payload:            remaining bytes of the frame
//
// The PacketProto length prefix and the conid are little-endian, the address
// bytes and UDP port are in network byte order. Getting this mixed up produces
// a gateway that silently drops every datagram, so the layout is centralized
// here and mirrored by app/src/main/cpp/udpgw_bridge.c.
package udpgw

import (
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net/netip"
	"sync"
	"sync/atomic"
)

const (
	// HeaderLen is the fixed udpgw header size (flags + conid).
	HeaderLen = 3
	// FrameLenSize is the PacketProto length prefix size.
	FrameLenSize = 2
	// MaxFramePayload is the largest PacketProto payload (frame body).
	MaxFramePayload = 0xffff
	// MaxPayloadSize bounds a single UDP payload leaving room for headers.
	MaxPayloadSize = 65000

	FlagKeepalive uint8 = 1 << 0
	FlagRebind    uint8 = 1 << 1
	FlagDNS       uint8 = 1 << 2
	FlagIPv6      uint8 = 1 << 3
)

var (
	// ErrShortPacket indicates a truncated frame or header.
	ErrShortPacket = errors.New("udpgw: short packet")
	// ErrTooLarge indicates a frame body that exceeds 65535 bytes or a UDP
	// payload that would not fit in one PacketProto frame.
	ErrTooLarge = errors.New("udpgw: packet too large")
	// ErrBadAddress indicates an invalid or unspecified address.
	ErrBadAddress = errors.New("udpgw: invalid address")
)

// Packet is one decoded or to-be-encoded udpgw message.
type Packet struct {
	Flags   uint8
	ConnID  uint16
	Addr    netip.AddrPort
	Payload []byte
}

func addrLen(p netip.Addr) int {
	if p.Is6() {
		return 16
	}
	return 4
}

// EncodeBody serializes p without the PacketProto length prefix. The returned
// slice is freshly allocated. Keepalive packets carry only the 3-byte header.
func EncodeBody(p Packet) ([]byte, error) {
	flags := p.Flags
	if flags&FlagKeepalive != 0 {
		return []byte{flags, byte(p.ConnID), byte(p.ConnID >> 8)}, nil
	}
	addr := p.Addr
	if !addr.IsValid() || addr.Port() == 0 {
		return nil, fmt.Errorf("%w: %v", ErrBadAddress, addr)
	}
	ip := addr.Addr().Unmap()
	if len(p.Payload) > MaxPayloadSize {
		return nil, ErrTooLarge
	}
	if !ip.Is4() && !ip.Is6() {
		return nil, fmt.Errorf("%w: %v", ErrBadAddress, ip)
	}
	alen := addrLen(ip)
	// Body = flags (1) + conid (2) + address (4 or 16) + port (2) + payload.
	if HeaderLen+alen+2+len(p.Payload) > MaxFramePayload {
		return nil, ErrTooLarge
	}
	if ip.Is6() {
		flags |= FlagIPv6
	}
	body := make([]byte, HeaderLen+alen+2+len(p.Payload))
	body[0] = flags
	binary.LittleEndian.PutUint16(body[1:3], p.ConnID)
	if ip.Is4() {
		v4 := ip.As4()
		copy(body[3:3+alen], v4[:])
	} else {
		v6 := ip.As16()
		copy(body[3:3+alen], v6[:])
	}
	off := HeaderLen + alen
	binary.BigEndian.PutUint16(body[off:off+2], addr.Port())
	copy(body[off+2:], p.Payload)
	return body, nil
}

// Encode serializes p with the PacketProto 2-byte little-endian length prefix.
func Encode(p Packet) ([]byte, error) {
	body, err := EncodeBody(p)
	if err != nil {
		return nil, err
	}
	out := make([]byte, FrameLenSize+len(body))
	binary.LittleEndian.PutUint16(out[:FrameLenSize], uint16(len(body)))
	copy(out[FrameLenSize:], body)
	return out, nil
}

// Decode parses an unframed body. The returned Payload aliases body.
func Decode(body []byte) (Packet, error) {
	if len(body) < HeaderLen {
		return Packet{}, ErrShortPacket
	}
	p := Packet{
		Flags:  body[0],
		ConnID: binary.LittleEndian.Uint16(body[1:3]),
	}
	if p.Flags&FlagKeepalive != 0 {
		return p, nil
	}
	rest := body[HeaderLen:]
	var ip netip.Addr
	var portOff int
	if p.Flags&FlagIPv6 != 0 {
		if len(rest) < 18 {
			return Packet{}, ErrShortPacket
		}
		var a [16]byte
		copy(a[:], rest[:16])
		ip = netip.AddrFrom16(a)
		portOff = 16
	} else {
		if len(rest) < 6 {
			return Packet{}, ErrShortPacket
		}
		var a [4]byte
		copy(a[:], rest[:4])
		ip = netip.AddrFrom4(a)
		portOff = 4
	}
	port := binary.BigEndian.Uint16(rest[portOff : portOff+2])
	if port == 0 {
		return Packet{}, ErrBadAddress
	}
	p.Addr = netip.AddrPortFrom(ip, port)
	p.Payload = rest[portOff+2:]
	return p, nil
}

// ReadPacket reads one PacketProto-framed udpgw packet from r.
func ReadPacket(r io.Reader) (Packet, error) {
	var hdr [FrameLenSize]byte
	if _, err := io.ReadFull(r, hdr[:]); err != nil {
		return Packet{}, err
	}
	n := int(binary.LittleEndian.Uint16(hdr[:]))
	if n < HeaderLen {
		return Packet{}, ErrShortPacket
	}
	body := make([]byte, n)
	if _, err := io.ReadFull(r, body); err != nil {
		if errors.Is(err, io.EOF) {
			return Packet{}, io.ErrUnexpectedEOF
		}
		return Packet{}, err
	}
	return Decode(body)
}

// WritePacket writes one framed udpgw packet in a single Write call.
func WritePacket(w io.Writer, p Packet) error {
	b, err := Encode(p)
	if err != nil {
		return err
	}
	_, err = w.Write(b)
	return err
}

// Session multiplexes UDP destinations over one framed stream (an SSH channel to
// a badvpn udpgw server). It is safe for concurrent use.
type Session struct {
	rw      io.ReadWriteCloser
	onData  func(addr netip.AddrPort, payload []byte)
	onClose func(error)

	mu        sync.Mutex
	byID      map[uint16]netip.AddrPort
	byAddr    map[netip.AddrPort]uint16
	nextConID uint16
	closed    bool

	writeMu sync.Mutex
	done    chan struct{}
	close   sync.Once
	errVal  atomic.Value
}

// NewSession wraps rw. nextConID seeds the connection ID allocator.
func NewSession(rw io.ReadWriteCloser, nextConID uint16) *Session {
	return &Session{
		rw:        rw,
		byID:      make(map[uint16]netip.AddrPort),
		byAddr:    make(map[netip.AddrPort]uint16),
		nextConID: nextConID,
		done:      make(chan struct{}),
	}
}

// SetHandlers installs the datagram and close callbacks. They must be set before
// Start is called.
func (s *Session) SetHandlers(onData func(addr netip.AddrPort, payload []byte), onClose func(error)) {
	s.onData = onData
	s.onClose = onClose
}

// Start launches the read loop.
func (s *Session) Start() { go s.readLoop() }

// Done is closed when the session ends.
func (s *Session) Done() <-chan struct{} { return s.done }

func (s *Session) closeWith(err error) {
	s.close.Do(func() {
		if err == nil {
			err = io.EOF
		}
		s.errVal.Store(err)
		s.mu.Lock()
		s.closed = true
		s.mu.Unlock()
		_ = s.rw.Close()
		close(s.done)
		if s.onClose != nil {
			s.onClose(err)
		}
	})
}

// Close terminates the session and closes the underlying stream.
func (s *Session) Close() { s.closeWith(io.EOF) }

func (s *Session) write(p Packet) error {
	b, err := Encode(p)
	if err != nil {
		return err
	}
	s.writeMu.Lock()
	defer s.writeMu.Unlock()
	if s.isClosed() {
		return io.ErrClosedPipe
	}
	_, err = s.rw.Write(b)
	if err != nil {
		s.closeWith(err)
	}
	return err
}

func (s *Session) isClosed() bool {
	select {
	case <-s.done:
		return true
	default:
		return false
	}
}

// Send transmits payload to addr, allocating a connection ID on first use.
func (s *Session) Send(addr netip.AddrPort, payload []byte) error {
	if !addr.IsValid() || addr.Port() == 0 {
		return fmt.Errorf("%w: %v", ErrBadAddress, addr)
	}
	addr = netip.AddrPortFrom(addr.Addr().Unmap(), addr.Port())
	s.mu.Lock()
	conid, ok := s.byAddr[addr]
	if !ok {
		if len(s.byID) >= 60000 {
			s.mu.Unlock()
			return errors.New("udpgw: connection ID space exhausted")
		}
		for {
			conid = s.nextConID
			s.nextConID++
			if _, used := s.byID[conid]; !used {
				break
			}
		}
		s.byID[conid] = addr
		s.byAddr[addr] = conid
	}
	s.mu.Unlock()
	return s.write(Packet{ConnID: conid, Addr: addr, Payload: payload})
}

// SendKeepalive sends a keepalive for conid 0 (badvpn ignores the conid for
// keepalives and answers with nothing).
func (s *Session) SendKeepalive() error {
	return s.write(Packet{Flags: FlagKeepalive, ConnID: 0})
}

func (s *Session) readLoop() {
	for {
		p, err := ReadPacket(s.rw)
		if err != nil {
			s.closeWith(err)
			return
		}
		if p.Flags&FlagKeepalive != 0 {
			continue
		}
		if !p.Addr.IsValid() {
			continue
		}
		addr := p.Addr
		s.mu.Lock()
		known := false
		if id, ok := s.byAddr[netip.AddrPortFrom(addr.Addr().Unmap(), addr.Port())]; ok && id == p.ConnID {
			known = true
		}
		s.mu.Unlock()
		if !known || s.onData == nil {
			continue
		}
		// p.Payload is freshly allocated by ReadPacket and safe to hand off.
		s.onData(addr, p.Payload)
	}
}
