package balancer

import (
	"io"
	"net"
	"sync"
	"sync/atomic"
	"time"

	"github.com/sharedpool/dnstt-android/go-core/socks5"
)

// relayHalfCloseGrace bounds how long the reverse direction may keep draining
// after the first direction of a relay has finished.
const relayHalfCloseGrace = 15 * time.Second

// relay forwards one downstream SOCKS5 session to a selected clone upstream.
// tx counts downstream→upstream bytes, rx counts upstream→downstream bytes.
type relay struct {
	b        *Balancer
	up       *upstream
	down     net.Conn
	upstream net.Conn
	mode     byte

	closeOnce sync.Once
	// pendingClient is the number of client bytes written since the last
	// upstream byte. It is only meaningful for CONNECT stall detection.
	pendingClient atomic.Int64
	lastActivity  atomic.Int64
	stalled       atomic.Bool
}

func (r *relay) close() {
	r.closeOnce.Do(func() {
		_ = r.down.Close()
		_ = r.upstream.Close()
	})
}

type readTracker struct {
	r      io.Reader
	onRead func(int)
}

func (t *readTracker) Read(p []byte) (int, error) {
	n, err := t.r.Read(p)
	if n > 0 && t.onRead != nil {
		t.onRead(n)
	}
	return n, err
}

type closeWriter interface{ CloseWrite() error }

func halfCloseWrite(c net.Conn) {
	if cw, ok := c.(closeWriter); ok {
		_ = cw.CloseWrite()
	}
}

func (r *relay) run() {
	r.lastActivity.Store(time.Now().UnixNano())

	// Watchdog: CONNECT only. If the client has sent bytes that have not yet
	// been answered and nothing moved in either direction for stallTimeout, the
	// upstream is considered stalled: the relay is closed and the clone
	// penalized so new connections are routed to a healthier clone.
	stopWatch := make(chan struct{})
	var watchWG sync.WaitGroup
	stallTimeout := time.Duration(r.b.cfg.StallTimeoutMs) * time.Millisecond
	if r.mode == socks5.CmdConnect && stallTimeout > 0 {
		watchWG.Add(1)
		go func() {
			defer watchWG.Done()
			interval := stallTimeout / 4
			if interval < 250*time.Millisecond {
				interval = 250 * time.Millisecond
			}
			if interval > 2*time.Second {
				interval = 2 * time.Second
			}
			ticker := time.NewTicker(interval)
			defer ticker.Stop()
			for {
				select {
				case <-stopWatch:
					return
				case <-ticker.C:
					if r.pendingClient.Load() > 0 &&
						time.Since(time.Unix(0, r.lastActivity.Load())) > stallTimeout {
						r.stalled.Store(true)
						r.b.logf("warn", "balancer: stall detected on upstream %s after %s; closing relay", r.up.id, stallTimeout.Round(time.Millisecond))
						r.b.recordFailure(r.up, "stalled relay")
						r.close()
						return
					}
				}
			}
		}()
	}

	var copyWG sync.WaitGroup
	copyWG.Add(2)
	firstDone := make(chan struct{})
	var firstOnce sync.Once
	signalFirst := func() { firstOnce.Do(func() { close(firstDone) }) }

	// Client → upstream (upload).
	go func() {
		defer copyWG.Done()
		defer signalFirst()
		_, err := io.Copy(r.upstream, &readTracker{r: r.down, onRead: func(n int) {
			r.pendingClient.Add(int64(n))
			r.lastActivity.Store(time.Now().UnixNano())
			r.b.addTx(int64(n))
		}})
		if err != nil {
			r.close()
			return
		}
		if r.mode == socks5.CmdConnect {
			halfCloseWrite(r.upstream)
		} else {
			// UDP-in-TCP has no half-close semantics; session over.
			r.close()
		}
	}()

	// Upstream → client (download).
	go func() {
		defer copyWG.Done()
		defer signalFirst()
		_, err := io.Copy(r.down, &readTracker{r: r.upstream, onRead: func(n int) {
			// Any upstream byte answers the pending client data. This pairs
			// request/response protocols correctly and avoids killing idle
			// keep-alive connections (pendingClient == 0 once answered).
			r.pendingClient.Store(0)
			r.lastActivity.Store(time.Now().UnixNano())
			r.b.addRx(int64(n))
		}})
		if err != nil {
			r.close()
			return
		}
		if r.mode == socks5.CmdConnect {
			halfCloseWrite(r.down)
		} else {
			r.close()
		}
	}()

	copiesDone := make(chan struct{})
	go func() {
		copyWG.Wait()
		close(copiesDone)
	}()

	// Grace timer starts only after the first direction has finished.
	select {
	case <-copiesDone:
	case <-firstDone:
		grace := time.NewTimer(relayHalfCloseGrace)
		select {
		case <-copiesDone:
		case <-grace.C:
			r.close()
			<-copiesDone
		}
		grace.Stop()
	}

	close(stopWatch)
	watchWG.Wait()
}
