package clone

import (
	"bytes"
	"context"
	"encoding/binary"
	"fmt"
	"net"
	"time"

	"golang.org/x/crypto/ssh"
)

type sshStreamAddr string

func (a sshStreamAddr) Network() string { return "ssh" }
func (a sshStreamAddr) String() string  { return string(a) }

// sshChanConn adapts an SSH channel to net.Conn while preserving CloseWrite so
// TCP half-close propagates as SSH_MSG_CHANNEL_EOF.
type sshChanConn struct {
	ssh.Channel
}

func (c *sshChanConn) LocalAddr() net.Addr              { return sshStreamAddr("ssh-local") }
func (c *sshChanConn) RemoteAddr() net.Addr             { return sshStreamAddr("ssh-remote") }
func (c *sshChanConn) SetDeadline(time.Time) error      { return nil }
func (c *sshChanConn) SetReadDeadline(time.Time) error  { return nil }
func (c *sshChanConn) SetWriteDeadline(time.Time) error { return nil }
func (c *sshChanConn) CloseWrite() error                { return c.Channel.CloseWrite() }

// directTCPIPPayload encodes an RFC 4254 "direct-tcpip" channel request:
// destination host string, destination port uint32, originator address string,
// originator port uint32.
func directTCPIPPayload(host string, port uint16) []byte {
	var b bytes.Buffer
	writeString := func(s string) {
		_ = binary.Write(&b, binary.BigEndian, uint32(len(s)))
		b.WriteString(s)
	}
	writeString(host)
	_ = binary.Write(&b, binary.BigEndian, uint32(port))
	writeString("127.0.0.1")
	_ = binary.Write(&b, binary.BigEndian, uint32(0))
	return b.Bytes()
}

// openSSHDirectTCP opens a direct-tcpip channel to host:port on the SSH server.
// The server resolves domain names, so no local DNS lookup happens inside the
// VPN (preventing DNS leaks). ctx cancellation closes the pending channel.
func openSSHDirectTCP(ctx context.Context, client *ssh.Client, host string, port uint16) (net.Conn, error) {
	if host == "" || port == 0 {
		return nil, fmt.Errorf("ssh: invalid destination %q:%d", host, port)
	}
	type openResult struct {
		ch   ssh.Channel
		reqs <-chan *ssh.Request
		err  error
	}
	chCh := make(chan openResult, 1)
	go func() {
		ch, reqs, err := client.OpenChannel("direct-tcpip", directTCPIPPayload(host, port))
		chCh <- openResult{ch: ch, reqs: reqs, err: err}
	}()
	select {
	case res := <-chCh:
		if res.err != nil {
			return nil, fmt.Errorf("ssh direct-tcpip %s:%d: %w", host, port, res.err)
		}
		go ssh.DiscardRequests(res.reqs)
		return &sshChanConn{Channel: res.ch}, nil
	case <-ctx.Done():
		// The pending OpenChannel may still succeed later; close it when it does
		// so the channel and smux stream are not leaked.
		go func() {
			res := <-chCh
			if res.ch != nil {
				_ = res.ch.Close()
			}
		}()
		return nil, fmt.Errorf("ssh direct-tcpip %s:%d: %w", host, port, ctx.Err())
	}
}
