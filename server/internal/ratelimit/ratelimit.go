// Package ratelimit counts events per key in fixed windows.
//
// One primitive covers both uses in Nookwatch: request budgets (Allow counts
// and checks in one step) and failure budgets (Fail counts, Blocked checks
// without counting), such as "5 failed pairing codes per 5 minutes per IP".
package ratelimit

import (
	"net/netip"
	"strings"
	"sync"
	"time"
)

// Window allows at most Max events per key in each Period.
type Window struct {
	max           int
	period        time.Duration
	now           func() time.Time
	sweepInterval time.Duration
	maxBuckets    int

	mu        sync.Mutex
	buckets   map[string]*bucket
	lastSweep time.Time
}

type bucket struct {
	start time.Time
	n     int
}

const (
	// sweepAt triggers periodic eviction of expired entries once reached.
	sweepAt = 4096
	// maxBuckets caps memory under key-flooding (e.g. rotated IPs).
	maxBuckets = 16384
	// defaultSweepInterval bounds full-map sweeps so bursts stay O(1) amortized.
	defaultSweepInterval = 10 * time.Second
)

// New returns a Window. now may be nil to use time.Now.
func New(max int, period time.Duration, now func() time.Time) *Window {
	if now == nil {
		now = time.Now
	}
	si := defaultSweepInterval
	if period > 0 && period < si {
		si = period
	}
	return &Window{
		max:           max,
		period:        period,
		now:           now,
		sweepInterval: si,
		maxBuckets:    maxBuckets,
		buckets:       map[string]*bucket{},
	}
}

// NormalizeIP canonicalises an IP string for rate-limit keys. IPv4-mapped IPv6
// addresses are unmapped to IPv4, and non-loopback IPv6 addresses are grouped
// into their /64 prefix so one host cannot evade limits by rotating interface
// identifiers. Non-IP keys are returned unchanged.
func NormalizeIP(raw string) string {
	s := strings.TrimSpace(raw)
	addr, err := netip.ParseAddr(s)
	if err != nil {
		return raw
	}
	addr = addr.Unmap()
	if addr.Is6() && !addr.IsLoopback() {
		p, err := addr.Prefix(64)
		if err == nil {
			return p.Masked().String()
		}
	}
	return addr.String()
}

// sweep drops expired buckets at most once per sweepInterval.
// The caller holds w.mu.
func (w *Window) sweep(now time.Time) {
	if len(w.buckets) < sweepAt {
		return
	}
	if !w.lastSweep.IsZero() && now.Sub(w.lastSweep) < w.sweepInterval {
		return
	}
	w.lastSweep = now
	for k, b := range w.buckets {
		if now.Sub(b.start) >= w.period {
			delete(w.buckets, k)
		}
	}
}

// lookup returns the live bucket for key, resetting or deleting it if expired,
// without allocating a new entry. The caller holds w.mu.
func (w *Window) lookup(key string, now time.Time) *bucket {
	b := w.buckets[key]
	if b == nil {
		return nil
	}
	if now.Sub(b.start) >= w.period {
		delete(w.buckets, key)
		return nil
	}
	return b
}

// getOrCreate returns the live bucket for key, or nil when the map is at its
// hard capacity cap after an eligible sweep. The caller holds w.mu.
func (w *Window) getOrCreate(key string, now time.Time) *bucket {
	if b := w.buckets[key]; b != nil {
		if now.Sub(b.start) >= w.period {
			b.start = now
			b.n = 0
		}
		return b
	}
	w.sweep(now)
	if len(w.buckets) >= w.maxBuckets {
		return nil
	}
	b := &bucket{start: now}
	w.buckets[key] = b
	return b
}

// Allow counts one event and reports whether it is within the budget.
// When the bucket table is saturated, unknown keys fail closed.
func (w *Window) Allow(key string) bool {
	w.mu.Lock()
	defer w.mu.Unlock()
	b := w.getOrCreate(key, w.now())
	if b == nil {
		return false
	}
	b.n++
	return b.n <= w.max
}

// Fail counts one failure without checking it.
func (w *Window) Fail(key string) {
	w.mu.Lock()
	defer w.mu.Unlock()
	if b := w.getOrCreate(key, w.now()); b != nil {
		b.n++
	}
}

// Blocked reports whether the key used up its budget, without allocating a new
// bucket for keys that have never failed.
func (w *Window) Blocked(key string) bool {
	w.mu.Lock()
	defer w.mu.Unlock()
	b := w.lookup(key, w.now())
	return b != nil && b.n >= w.max
}

// RetryAfter returns how long until the key's window resets.
func (w *Window) RetryAfter(key string) time.Duration {
	w.mu.Lock()
	defer w.mu.Unlock()
	now := w.now()
	b := w.lookup(key, now)
	if b == nil {
		if len(w.buckets) >= w.maxBuckets {
			d := w.sweepInterval
			if d < time.Second {
				d = time.Second
			}
			return d
		}
		return time.Second
	}
	d := w.period - now.Sub(b.start)
	if d < time.Second {
		d = time.Second
	}
	return d
}

// Len returns the number of tracked keys currently held in memory.
func (w *Window) Len() int {
	w.mu.Lock()
	defer w.mu.Unlock()
	return len(w.buckets)
}
