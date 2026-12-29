// Package logbuf implements the bounded, filterable ring buffer behind the
// Android log viewer. Secrets must never be logged by callers.
package logbuf

import (
	"strings"
	"sync"
	"time"
	"unicode/utf8"
)

// Entry is one log line.
type Entry struct {
	Seq     uint64 `json:"seq"`
	TimeMs  int64  `json:"timeMs"`
	Level   string `json:"level"`
	Source  string `json:"source"`
	CloneID string `json:"cloneId,omitempty"`
	Message string `json:"message"`
}

// Query selects log entries. Level is a minimum severity
// (debug < info < warn < error); empty or "all" disables level filtering.
type Query struct {
	Level   string `json:"level,omitempty"`
	CloneID string `json:"cloneId,omitempty"`
	AfterSeq uint64 `json:"afterSeq,omitempty"`
	Limit   int    `json:"limit,omitempty"`
}

// Result is returned to the UI or the JSON export.
type Result struct {
	Entries    []Entry `json:"entries"`
	NextCursor uint64  `json:"nextCursor"`
	OldestSeq  uint64  `json:"oldestSeq"`
	NewestSeq  uint64  `json:"newestSeq"`
	Dropped    uint64  `json:"dropped"`
	Returned   int     `json:"returned"`
	Truncated  bool    `json:"truncated,omitempty"`
}

const (
	maxMessageBytes = 2048
	maxQueryLimit   = 5000
)

// Ring is a thread-safe bounded log buffer. The oldest entries are overwritten
// once capacity is reached; Dropped counts how many were evicted.
type Ring struct {
	mu      sync.Mutex
	entries []Entry
	start   int
	count   int
	nextSeq uint64
	dropped uint64
}

// New creates a ring buffer holding at most max entries (default 2000).
func New(max int) *Ring {
	if max <= 0 {
		max = 2000
	}
	return &Ring{entries: make([]Entry, max)}
}

func normalizeLevel(level string) string {
	switch strings.ToLower(strings.TrimSpace(level)) {
	case "debug":
		return "debug"
	case "warn", "warning":
		return "warn"
	case "error", "err":
		return "error"
	default:
		return "info"
	}
}

func levelRank(level string) int {
	switch normalizeLevel(level) {
	case "debug":
		return 0
	case "info":
		return 1
	case "warn":
		return 2
	default:
		return 3
	}
}

func sanitizeMessage(s string) string {
	if len(s) > maxMessageBytes {
		s = s[:maxMessageBytes]
		for len(s) > 0 && !utf8.ValidString(s) {
			s = s[:len(s)-1]
		}
		s += "…"
	}
	return s
}

// Add appends a log entry. now is unix milliseconds.
func (r *Ring) Add(now int64, level, source, cloneID, message string) {
	level = normalizeLevel(level)
	source = strings.TrimSpace(source)
	if source == "" {
		source = "core"
	}
	if len(source) > 48 {
		source = source[:48]
	}
	entry := Entry{
		TimeMs:  now,
		Level:   level,
		Source:  source,
		CloneID: cloneID,
		Message: sanitizeMessage(message),
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	r.nextSeq++
	entry.Seq = r.nextSeq
	if r.count < len(r.entries) {
		idx := (r.start + r.count) % len(r.entries)
		r.entries[idx] = entry
		r.count++
		return
	}
	// Full: overwrite the oldest slot and advance the start pointer.
	r.entries[r.start] = entry
	r.start = (r.start + 1) % len(r.entries)
	r.dropped++
}

// Query returns matching entries in sequence order.
func (r *Ring) Query(q Query) Result {
	minRank := -1
	if lv := strings.ToLower(strings.TrimSpace(q.Level)); lv != "" && lv != "all" {
		minRank = levelRank(lv)
	}
	limit := q.Limit
	if limit <= 0 {
		limit = 500
	}
	if limit > maxQueryLimit {
		limit = maxQueryLimit
	}

	r.mu.Lock()
	res := Result{
		Entries:   make([]Entry, 0, min(limit, r.count)),
		OldestSeq: 0,
		NewestSeq: r.nextSeq,
		Dropped:   r.dropped,
	}
	if r.count > 0 {
		res.OldestSeq = r.entries[r.start].Seq
	}
	for i := 0; i < r.count; i++ {
		e := r.entries[(r.start+i)%len(r.entries)]
		if e.Seq <= q.AfterSeq {
			continue
		}
		if minRank >= 0 && levelRank(e.Level) < minRank {
			continue
		}
		if q.CloneID != "" && e.CloneID != q.CloneID {
			continue
		}
		if len(res.Entries) >= limit {
			res.Truncated = true
			break
		}
		res.Entries = append(res.Entries, e)
		res.NextCursor = e.Seq
	}
	r.mu.Unlock()
	if res.NextCursor == 0 {
		res.NextCursor = q.AfterSeq
		if res.NewestSeq < res.NextCursor {
			res.NextCursor = res.NewestSeq
		}
	}
	res.Returned = len(res.Entries)
	return res
}

// Stats summarises the ring without copying entries.
func (r *Ring) Stats() (count int, dropped uint64, oldest, newest uint64) {
	r.mu.Lock()
	defer r.mu.Unlock()
	count = r.count
	dropped = r.dropped
	newest = r.nextSeq
	if r.count > 0 {
		oldest = r.entries[r.start].Seq
	}
	return
}

// Reset clears all entries and resumes sequence numbering at one.
func (r *Ring) Reset() {
	r.mu.Lock()
	defer r.mu.Unlock()
	for i := range r.entries {
		r.entries[i] = Entry{}
	}
	r.start = 0
	r.count = 0
	r.nextSeq = 0
	r.dropped = 0
}

func min(a, b int) int {
	if a < b {
		return a
	}
	return b
}

// NowMs is a small helper for callers that do not already have a timestamp.
func NowMs() int64 { return time.Now().UnixMilli() }
