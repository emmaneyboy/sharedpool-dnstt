// Package socks5 contains the SOCKS5 wire helpers shared by the clone-local
// upstream servers and the local balancer. It also implements the HEV
// "UDP-in-TCP" frame format used when the balancer is configured with
// socks5.udp = "tcp" (CMD 0x05).
package socks5

import (
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"unicode"
)

const (
	Version = 0x05

	MethodNoAuth       = 0x00
	MethodNoAcceptable = 0xff

	CmdConnect   = 0x01
	CmdUDPInTCP  = 0x05

	RepSuccess              = 0x00
	RepGeneralFailure       = 0x01
	RepNotAllowed           = 0x02
	RepNetworkUnreachable   = 0x03
	RepHostUnreachable      = 0x04
	RepConnectionRefused    = 0x05
	RepTTLExpired           = 0x06
	RepCommandNotSupported  = 0x07
	RepAddressNotSupported  = 0x08

	AtypIPv4   = 0x01
	AtypDomain = 0x03
	AtypIPv6   = 0x04

	// MaxUDPFrameData matches HEV's 16-bit datlen.
	MaxUDPFrameData = 0xffff
)

var (
	ErrShortRead      = errors.New("socks5: short read")
	ErrBadVersion     = errors.New("socks5: unsupported version")
	ErrNoAuth         = errors.New("socks5: client did not offer no-auth")
	ErrBadAddress     = errors.New("socks5: malformed address")
	ErrReplyNotSuccess = errors.New("socks5: upstream rejected request")
)

// Addr is a SOCKS5 destination address. Host is always populated (an IP literal
// for ATYP IPv4/IPv6, the domain for ATYP domain).
type Addr struct {
	Atyp byte
	Host string
	Port uint16
}

// ParseAddr converts a host:port string (or bare IP) into a SOCKS5 address.
// IP literals get a compact ATYP; everything else is treated as a domain.
func ParseAddr(hostport string, defaultPort uint16) (Addr, error) {
	hostport = strings.TrimSpace(hostport)
	if hostport == "" {
		return Addr{}, fmt.Errorf("%w: empty", ErrBadAddress)
	}
	host := hostport
	port := defaultPort
	if h, p, err := net.SplitHostPort(hostport); err == nil {
		host = h
		pv, perr := strconv.ParseUint(p, 10, 16)
		if perr != nil || pv == 0 {
			return Addr{}, fmt.Errorf("%w: bad port in %q", ErrBadAddress, hostport)
		}
		port = uint16(pv)
	}
	if port == 0 {
		return Addr{}, fmt.Errorf("%w: missing port", ErrBadAddress)
	}
	host = strings.Trim(host, "[]")
	if ip, err := netip.ParseAddr(host); err == nil {
		ip = ip.Unmap()
		return AddrFromAddrPort(netip.AddrPortFrom(ip, port)), nil
	}
	return Addr{Atyp: AtypDomain, Host: strings.ToLower(host), Port: port}, nil
}

// AddrFromAddrPort builds an Addr from a netip.AddrPort.
func AddrFromAddrPort(ap netip.AddrPort) Addr {
	ip := ap.Addr().Unmap()
	if ip.Is6() {
		return Addr{Atyp: AtypIPv6, Host: ip.String(), Port: ap.Port()}
	}
	return Addr{Atyp: AtypIPv4, Host: ip.String(), Port: ap.Port()}
}

// AddrPort converts an IP-based Addr to netip.AddrPort.
func (a Addr) AddrPort() (netip.AddrPort, error) {
	if a.Atyp != AtypIPv4 && a.Atyp != AtypIPv6 {
		return netip.AddrPort{}, fmt.Errorf("%w: not an IP address", ErrBadAddress)
	}
	ip, err := netip.ParseAddr(a.Host)
	if err != nil {
		return netip.AddrPort{}, fmt.Errorf("%w: %v", ErrBadAddress, err)
	}
	return netip.AddrPortFrom(ip.Unmap(), a.Port), nil
}

// HostPort returns a "host:port" string suitable for net.Dial / SSH direct-tcpip.
func (a Addr) HostPort() string {
	return net.JoinHostPort(a.Host, strconv.Itoa(int(a.Port)))
}

// Encode appends the SOCKS5 address encoding (ATYP + address + big-endian port).
func (a Addr) Encode() ([]byte, error) {
	var ip netip.Addr
	switch a.Atyp {
	case AtypIPv4, AtypIPv6:
		parsed, err := netip.ParseAddr(a.Host)
		if err != nil {
			return nil, fmt.Errorf("%w: %v", ErrBadAddress, err)
		}
		parsed = parsed.Unmap()
		if a.Atyp == AtypIPv4 && !parsed.Is4() {
			a.Atyp = AtypIPv6
		}
		if a.Atyp == AtypIPv6 && !parsed.Is6() {
			return nil, fmt.Errorf("%w: IPv6 ATYP with IPv4 host", ErrBadAddress)
		}
		ip = parsed
	case AtypDomain:
		h := a.Host
		if h == "" || len(h) > 255 {
			return nil, fmt.Errorf("%w: domain length", ErrBadAddress)
		}
		if strings.IndexFunc(h, func(r rune) bool {
			return unicode.IsSpace(r) || unicode.IsControl(r) || r == '/'
		}) >= 0 {
			return nil, fmt.Errorf("%w: domain contains invalid characters", ErrBadAddress)
		}
		out := make([]byte, 0, 1+1+len(h)+2)
		out = append(out, AtypDomain, byte(len(h)))
		out = append(out, h...)
		out = binary.BigEndian.AppendUint16(out, a.Port)
		return out, nil
	default:
		return nil, fmt.Errorf("%w: unknown ATYP %d", ErrBadAddress, a.Atyp)
	}
	out := make([]byte, 0, 1+16+2)
	if ip.Is4() {
		out = append(out, AtypIPv4)
		v4 := ip.As4()
		out = append(out, v4[:]...)
	} else {
		out = append(out, AtypIPv6)
		v6 := ip.As16()
		out = append(out, v6[:]...)
	}
	out = binary.BigEndian.AppendUint16(out, a.Port)
	return out, nil
}

// DecodeAddr decodes a SOCKS5 address from the front of b, returning the
// address and number of bytes consumed.
func DecodeAddr(b []byte) (Addr, int, error) {
	if len(b) < 1 {
		return Addr{}, 0, ErrShortRead
	}
	switch b[0] {
	case AtypIPv4:
		if len(b) < 1+4+2 {
			return Addr{}, 0, ErrShortRead
		}
		ip := netip.AddrFrom4([4]byte{b[1], b[2], b[3], b[4]})
		port := binary.BigEndian.Uint16(b[5:7])
		return Addr{Atyp: AtypIPv4, Host: ip.String(), Port: port}, 7, nil
	case AtypIPv6:
		if len(b) < 1+16+2 {
			return Addr{}, 0, ErrShortRead
		}
		var raw [16]byte
		copy(raw[:], b[1:17])
		ip := netip.AddrFrom16(raw).Unmap()
		port := binary.BigEndian.Uint16(b[17:19])
		return Addr{Atyp: AtypIPv6, Host: ip.String(), Port: port}, 19, nil
	case AtypDomain:
		if len(b) < 2 {
			return Addr{}, 0, ErrShortRead
		}
		n := int(b[1])
		if n == 0 || len(b) < 2+n+2 {
			return Addr{}, 0, ErrBadAddress
		}
		host := strings.ToLower(string(b[2 : 2+n]))
		port := binary.BigEndian.Uint16(b[2+n : 4+n])
		if strings.IndexFunc(host, func(r rune) bool {
			return unicode.IsSpace(r) || unicode.IsControl(r) || r == '/'
		}) >= 0 {
			return Addr{}, 0, ErrBadAddress
		}
		return Addr{Atyp: AtypDomain, Host: host, Port: port}, 2 + n + 2, nil
	default:
		return Addr{}, 0, fmt.Errorf("%w: unknown ATYP %d", ErrBadAddress, b[0])
	}
}

// ReadAddr reads a SOCKS5 address from r.
func ReadAddr(r io.Reader) (Addr, error) {
	var atyp [1]byte
	if _, err := io.ReadFull(r, atyp[:]); err != nil {
		return Addr{}, eofToShort(err)
	}
	var rest, read []byte
	switch atyp[0] {
	case AtypIPv4:
		rest = make([]byte, 6)
	case AtypIPv6:
		rest = make([]byte, 18)
	case AtypDomain:
		var l [1]byte
		if _, err := io.ReadFull(r, l[:]); err != nil {
			return Addr{}, eofToShort(err)
		}
		if l[0] == 0 {
			return Addr{}, ErrBadAddress
		}
		// DecodeAddr expects the length byte, so keep it in front of the name.
		rest = make([]byte, 1+int(l[0])+2)
		rest[0] = l[0]
		read = rest[1:]
	default:
		return Addr{}, fmt.Errorf("%w: unknown ATYP %d", ErrBadAddress, atyp[0])
	}
	if read == nil {
		read = rest
	}
	if _, err := io.ReadFull(r, read); err != nil {
		return Addr{}, eofToShort(err)
	}
	a, _, err := DecodeAddr(append(atyp[:], rest...))
	return a, err
}

func eofToShort(err error) error {
	if errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF) {
		return fmt.Errorf("%w: %v", ErrShortRead, err)
	}
	return err
}

// ServerHandshake performs the no-auth SOCKS5 greeting from the server side.
func ServerHandshake(rw io.ReadWriter) error {
	var hdr [2]byte
	if _, err := io.ReadFull(rw, hdr[:]); err != nil {
		return eofToShort(err)
	}
	if hdr[0] != Version {
		return fmt.Errorf("%w: %d", ErrBadVersion, hdr[0])
	}
	methods := make([]byte, int(hdr[1]))
	if _, err := io.ReadFull(rw, methods); err != nil {
		return eofToShort(err)
	}
	for _, m := range methods {
		if m == MethodNoAuth {
			_, err := rw.Write([]byte{Version, MethodNoAuth})
			return err
		}
	}
	_, _ = rw.Write([]byte{Version, MethodNoAcceptable})
	return ErrNoAuth
}

// ClientHandshake performs the no-auth SOCKS5 greeting from the client side.
func ClientHandshake(rw io.ReadWriter) error {
	if _, err := rw.Write([]byte{Version, 1, MethodNoAuth}); err != nil {
		return err
	}
	var resp [2]byte
	if _, err := io.ReadFull(rw, resp[:]); err != nil {
		return eofToShort(err)
	}
	if resp[0] != Version {
		return fmt.Errorf("%w: %d", ErrBadVersion, resp[0])
	}
	if resp[1] != MethodNoAuth {
		return ErrNoAuth
	}
	return nil
}

// Request is a SOCKS5 request header.
type Request struct {
	Cmd  byte
	Dest Addr
}

// ReadRequest reads a SOCKS5 request (VER CMD RSV ATYP ADDR PORT).
func ReadRequest(r io.Reader) (Request, error) {
	var hdr [3]byte
	if _, err := io.ReadFull(r, hdr[:]); err != nil {
		return Request{}, eofToShort(err)
	}
	if hdr[0] != Version {
		return Request{}, fmt.Errorf("%w: %d", ErrBadVersion, hdr[0])
	}
	if hdr[2] != 0 {
		return Request{}, fmt.Errorf("%w: reserved byte %d", ErrBadVersion, hdr[2])
	}
	dest, err := ReadAddr(r)
	if err != nil {
		return Request{}, err
	}
	return Request{Cmd: hdr[1], Dest: dest}, nil
}

// WriteRequest sends a SOCKS5 request.
func WriteRequest(w io.Writer, cmd byte, dest Addr) error {
	enc, err := dest.Encode()
	if err != nil {
		return err
	}
	buf := make([]byte, 0, 4+len(enc))
	buf = append(buf, Version, cmd, 0x00)
	buf = append(buf, enc...)
	_, err = w.Write(buf)
	return err
}

// WriteReply sends a SOCKS5 reply with the supplied bind address. Addresses with
// an ATYP/port/ATYP mismatch are normalized. An empty bind address becomes
// 0.0.0.0:0.
func WriteReply(w io.Writer, rep byte, bind Addr) error {
	if bind.Atyp == 0 {
		bind = Addr{Atyp: AtypIPv4, Host: "0.0.0.0"}
	}
	enc, err := bind.Encode()
	if err != nil {
		enc = []byte{AtypIPv4, 0, 0, 0, 0, 0, 0}
	}
	buf := make([]byte, 0, 3+len(enc))
	buf = append(buf, Version, rep, 0x00)
	buf = append(buf, enc...)
	_, err = w.Write(buf)
	return err
}

// WriteReplyCode sends a SOCKS5 reply with bind address 0.0.0.0:0.
func WriteReplyCode(w io.Writer, rep byte) error {
	return WriteReply(w, rep, Addr{Atyp: AtypIPv4, Host: "0.0.0.0"})
}

// ReadReply reads a SOCKS5 reply. A non-zero REP is returned in rep together
// with a nil error; transport and parsing failures return an error.
func ReadReply(r io.Reader) (rep byte, bind Addr, err error) {
	var hdr [3]byte
	if _, err := io.ReadFull(r, hdr[:]); err != nil {
		return 0, Addr{}, eofToShort(err)
	}
	if hdr[0] != Version {
		return 0, Addr{}, fmt.Errorf("%w: %d", ErrBadVersion, hdr[0])
	}
	bind, err = ReadAddr(r)
	if err != nil {
		return hdr[1], Addr{}, err
	}
	return hdr[1], bind, nil
}

// Frame is one HEV UDP-in-TCP datagram.
type Frame struct {
	Dest    Addr
	Payload []byte
}

// ErrBadFrame indicates a malformed HEV UDP-in-TCP frame.
var ErrBadFrame = errors.New("socks5: malformed UDP-in-TCP frame")

// ReadFrame reads one HEV UDP-in-TCP frame:
//
//	datlen uint16 BE (payload bytes only)
//	hdrlen uint8    (3 + length of the encoded SOCKS5 address)
//	ATYP ADDR PORT  (hdrlen - 3 bytes)
//	payload         (datlen bytes)
func ReadFrame(r io.Reader) (Frame, error) {
	var prefix [3]byte
	if _, err := io.ReadFull(r, prefix[:]); err != nil {
		return Frame{}, eofToShort(err)
	}
	datlen := int(binary.BigEndian.Uint16(prefix[0:2]))
	hdrlen := int(prefix[2])
	alen := hdrlen - 3
	if hdrlen < 5 || alen < 4 || alen > 1+1+255+2 {
		return Frame{}, fmt.Errorf("%w: hdrlen %d", ErrBadFrame, hdrlen)
	}
	addrBuf := make([]byte, alen)
	if _, err := io.ReadFull(r, addrBuf); err != nil {
		return Frame{}, eofToShort(err)
	}
	dest, n, err := DecodeAddr(addrBuf)
	if err != nil {
		return Frame{}, fmt.Errorf("%w: %v", ErrBadFrame, err)
	}
	if n != alen {
		return Frame{}, fmt.Errorf("%w: address length mismatch (hdrlen=%d, used=%d)", ErrBadFrame, hdrlen, n+3)
	}
	payload := make([]byte, datlen)
	if datlen > 0 {
		if _, err := io.ReadFull(r, payload); err != nil {
			return Frame{}, eofToShort(err)
		}
	}
	return Frame{Dest: dest, Payload: payload}, nil
}

// WriteFrame writes one HEV UDP-in-TCP frame.
func WriteFrame(w io.Writer, f Frame) error {
	addr, err := f.Dest.Encode()
	if err != nil {
		return err
	}
	if len(f.Payload) > MaxUDPFrameData {
		return fmt.Errorf("%w: payload too large", ErrBadFrame)
	}
	if len(addr) > 255-3 {
		return fmt.Errorf("%w: address too long", ErrBadFrame)
	}
	buf := make([]byte, 0, 3+len(addr)+len(f.Payload))
	buf = binary.BigEndian.AppendUint16(buf, uint16(len(f.Payload)))
	buf = append(buf, byte(3+len(addr)))
	buf = append(buf, addr...)
	buf = append(buf, f.Payload...)
	_, err = w.Write(buf)
	return err
}

// ErrorToReply maps an SSH dial error to the closest SOCKS5 reply code.
func ErrorToReply(err error) byte {
	if err == nil {
		return RepSuccess
	}
	msg := strings.ToLower(err.Error())
	switch {
	case strings.Contains(msg, "refused"):
		return RepConnectionRefused
	case strings.Contains(msg, "not permitted"), strings.Contains(msg, "denied"), strings.Contains(msg, "prohibited"):
		return RepNotAllowed
	case strings.Contains(msg, "network is unreachable"), strings.Contains(msg, "no route"):
		return RepNetworkUnreachable
	case strings.Contains(msg, "no such host"), strings.Contains(msg, "host is down"), strings.Contains(msg, "unreachable"):
		return RepHostUnreachable
	default:
		return RepGeneralFailure
	}
}
