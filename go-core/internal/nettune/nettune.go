// Package nettune applies low-level TCP socket tuning shared by clone-local
// SOCKS servers and the local balancer. All functions are best-effort: a
// platform that rejects a particular option must not break connectivity.
package nettune

import (
	"net"
	"syscall"
	"time"
)

// Options controls TuneTCP. Zero values select sensible defaults.
type Options struct {
	SendBuffer int
	RecvBuffer int
	KeepAlive  bool
	KeepAlivePeriod time.Duration
	NoDelay    bool
}

// DefaultOptions are tuned for high-latency mobile tunnels: generous socket
// buffers keep the SSH/KCP pipeline fed while BDP is large.
func DefaultOptions() Options {
	return Options{
		SendBuffer:      256 * 1024,
		RecvBuffer:      256 * 1024,
		KeepAlive:       true,
		KeepAlivePeriod: 15 * time.Second,
		NoDelay:         true,
	}
}

// TuneTCP applies TCP_NODELAY, SO_SNDBUF, SO_RCVBUF and keepalive settings.
func TuneTCP(c net.Conn, opt Options) {
	if c == nil {
		return
	}
	tc, ok := c.(*net.TCPConn)
	if !ok {
		return
	}
	// Go enables TCP_NODELAY by default on TCPConn, so disable it explicitly
	// when the option is off.
	_ = tc.SetNoDelay(opt.NoDelay)
	if opt.SendBuffer > 0 {
		_ = tc.SetWriteBuffer(opt.SendBuffer)
	}
	if opt.RecvBuffer > 0 {
		_ = tc.SetReadBuffer(opt.RecvBuffer)
	}
	if opt.KeepAlive {
		_ = tc.SetKeepAlive(true)
		if opt.KeepAlivePeriod > 0 {
			_ = tc.SetKeepAlivePeriod(opt.KeepAlivePeriod)
		}
		if raw, err := tc.SyscallConn(); err == nil {
			_ = raw.Control(func(fd uintptr) {
				// TCP_KEEPIDLE (4), TCP_KEEPINTVL (5), TCP_KEEPCNT (6) on Linux/Android.
				_ = syscall.SetsockoptInt(int(fd), syscall.IPPROTO_TCP, 4, int(opt.KeepAlivePeriod/time.Second))
				_ = syscall.SetsockoptInt(int(fd), syscall.IPPROTO_TCP, 5, 5)
				_ = syscall.SetsockoptInt(int(fd), syscall.IPPROTO_TCP, 6, 4)
			})
		}
	}
}
