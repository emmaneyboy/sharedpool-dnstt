package logbuf

import (
	"fmt"
	"strings"
	"sync"
	"testing"
	"unicode/utf8"
)

func TestRingBoundedEvictionAndStats(t *testing.T) {
	r := New(3)
	for i := 1; i <= 5; i++ {
		r.Add(int64(1000+i), "info", "test", "", fmt.Sprintf("msg-%d", i))
	}
	count, dropped, oldest, newest := r.Stats()
	if count != 3 || dropped != 2 || oldest != 3 || newest != 5 {
		t.Fatalf("stats = count=%d dropped=%d oldest=%d newest=%d", count, dropped, oldest, newest)
	}
	res := r.Query(Query{})
	if res.Returned != 3 || len(res.Entries) != 3 {
		t.Fatalf("query returned %d entries: %+v", res.Returned, res.Entries)
	}
	for i, e := range res.Entries {
		wantSeq := uint64(i + 3)
		if e.Seq != wantSeq || e.Message != fmt.Sprintf("msg-%d", wantSeq) {
			t.Fatalf("entry %d = %+v, want seq %d", i, e, wantSeq)
		}
	}
	if res.NextCursor != 5 || res.OldestSeq != 3 || res.NewestSeq != 5 || res.Dropped != 2 || res.Truncated {
		t.Fatalf("query metadata = %+v", res)
	}
}

func TestRingDefaultCapacityAndInvalidCapacity(t *testing.T) {
	for _, n := range []int{0, -5} {
		r := New(n)
		if got := len(r.entries); got != 2000 {
			t.Fatalf("New(%d) capacity = %d, want 2000", n, got)
		}
	}
}

func TestRingLevelFilterIsMinimumSeverity(t *testing.T) {
	r := New(100)
	r.Add(1, "debug", "pool", "", "d")
	r.Add(2, "info", "pool", "", "i")
	r.Add(3, "warning", "balancer", "", "w")
	r.Add(4, "error", "clone:c1", "c1", "e")
	r.Add(5, "bogus", "engine", "", "normalized-info")

	if got := r.Query(Query{Level: "all"}).Returned; got != 5 {
		t.Fatalf("level=all returned %d, want 5", got)
	}
	if got := r.Query(Query{}).Returned; got != 5 {
		t.Fatalf("empty level returned %d, want 5", got)
	}
	if got := r.Query(Query{Level: "debug"}).Returned; got != 5 {
		t.Fatalf("level=debug returned %d, want 5", got)
	}
	if got := r.Query(Query{Level: "info"}).Returned; got != 4 {
		t.Fatalf("level=info returned %d, want 4", got)
	}
	if got := r.Query(Query{Level: "warn"}).Returned; got != 2 {
		t.Fatalf("level=warn returned %d, want 2", got)
	}
	warn := r.Query(Query{Level: "warn"})
	for _, e := range warn.Entries {
		if e.Level != "warn" && e.Level != "error" {
			t.Fatalf("warn filter included %q (%+v)", e.Level, e)
		}
	}
	errRes := r.Query(Query{Level: "ERROR"})
	if errRes.Returned != 1 || errRes.Entries[0].Message != "e" {
		t.Fatalf("level=ERROR result = %+v", errRes)
	}
}

func TestRingCloneFilterAfterSeqPaginationAndLimit(t *testing.T) {
	r := New(50)
	for i := 0; i < 10; i++ {
		clone := ""
		if i%2 == 0 {
			clone = "c1"
		} else {
			clone = "c2"
		}
		// The source is deliberately different from the clone ID: filtering
		// must use Entry.CloneID.
		r.Add(int64(i), "info", "clone:"+clone, clone, fmt.Sprintf("m%d", i))
	}
	res := r.Query(Query{CloneID: "c1"})
	if res.Returned != 5 {
		t.Fatalf("clone filter returned %d, want 5", res.Returned)
	}
	for _, e := range res.Entries {
		if e.CloneID != "c1" {
			t.Fatalf("clone filter leak: %+v", e)
		}
	}

	// Pagination: afterSeq skips earlier matches and NextCursor advances.
	p1 := r.Query(Query{Limit: 3})
	if p1.Returned != 3 || !p1.Truncated || p1.NextCursor != p1.Entries[2].Seq {
		t.Fatalf("page 1 = %+v", p1)
	}
	p2 := r.Query(Query{AfterSeq: p1.NextCursor, Limit: 3})
	if p2.Returned != 3 || p2.Entries[0].Seq != p1.NextCursor+1 {
		t.Fatalf("page 2 = %+v", p2)
	}
	p3 := r.Query(Query{AfterSeq: p2.NextCursor, Limit: 10})
	if p3.Returned != 4 || p3.Truncated {
		t.Fatalf("page 3 = %+v", p3)
	}
	p4 := r.Query(Query{AfterSeq: p3.NextCursor})
	if p4.Returned != 0 || p4.NextCursor != 10 {
		t.Fatalf("page after end = %+v", p4)
	}

	// A filter matching nothing keeps the cursor stable and clamps it to newest.
	empty := r.Query(Query{AfterSeq: 99})
	if empty.Returned != 0 || empty.NextCursor != 10 {
		t.Fatalf("after end empty query = %+v", empty)
	}

	// Limits are clamped to the maximum page size.
	r2 := New(10)
	for i := 0; i < 12; i++ {
		r2.Add(int64(i), "info", "src", "", "x")
	}
	big := r2.Query(Query{Limit: 99999})
	if big.Returned != 10 || big.Truncated {
		t.Fatalf("clamped query = %+v", big)
	}
	first := r2.Query(Query{Limit: 2})
	// r2 holds seq 3..12 (capacity 10), so the first page is seq 3,4.
	if first.Returned != 2 || !first.Truncated || first.NextCursor != 4 {
		t.Fatalf("small limit query = %+v", first)
	}
}

func TestRingNormalizationAndSanitization(t *testing.T) {
	r := New(10)
	long := strings.Repeat("é", 2000) // 4000 bytes, multibyte
	r.Add(1, "WARN", "  ", "", long)
	r.Add(2, "info", strings.Repeat("s", 100), "", "ok")
	res := r.Query(Query{})
	if len(res.Entries) != 2 {
		t.Fatalf("entries = %d", len(res.Entries))
	}
	e := res.Entries[0]
	if e.Level != "warn" || e.Source != "core" {
		t.Fatalf("normalized entry = %+v", e)
	}
	if len(e.Message) > maxMessageBytes+len("…") {
		t.Fatalf("message length = %d bytes, want <= %d", len(e.Message), maxMessageBytes+len("…"))
	}
	if !utf8.ValidString(e.Message) {
		t.Fatal("truncated message is not valid UTF-8")
	}
	if !strings.HasSuffix(e.Message, "…") {
		t.Fatal("truncated message lacks ellipsis")
	}
	if got := res.Entries[1].Source; len(got) != 48 {
		t.Fatalf("long source length = %d, want 48", len(got))
	}
}

func TestRingResetAndConcurrentUse(t *testing.T) {
	r := New(128)
	r.Add(1, "info", "src", "", "before")
	r.Reset()
	count, dropped, _, newest := r.Stats()
	if count != 0 || dropped != 0 || newest != 0 {
		t.Fatalf("after reset: count=%d dropped=%d newest=%d", count, dropped, newest)
	}
	if res := r.Query(Query{}); res.Returned != 0 || len(res.Entries) != 0 || res.NextCursor != 0 {
		t.Fatalf("query after reset = %+v", res)
	}
	r.Add(2, "info", "src", "", "after-reset")
	res := r.Query(Query{})
	if res.Returned != 1 || res.Entries[0].Seq != 1 {
		t.Fatalf("sequence did not restart after reset: %+v", res.Entries)
	}

	var wg sync.WaitGroup
	for w := 0; w < 8; w++ {
		wg.Add(1)
		go func(w int) {
			defer wg.Done()
			for i := 0; i < 100; i++ {
				r.Add(int64(i), "info", fmt.Sprintf("w%d", w), fmt.Sprintf("c%d", w%2), "m")
				_ = r.Query(Query{Level: "debug", Limit: 10})
				_, _, _, _ = r.Stats()
			}
		}(w)
	}
	wg.Wait()
	count, _, _, newest = r.Stats()
	if count != 128 || newest != 801 {
		t.Fatalf("after concurrent adds: count=%d newest=%d", count, newest)
	}
}
