// Package ratelimit counts events per key in fixed windows.
//
// One primitive covers both uses in Nookwatch: request budgets (Allow counts
// and checks in one step) and failure budgets (Fail counts, Blocked checks
// without counting), such as "5 failed pairing codes per 5 minutes per IP".
package ratelimit

import (
	"sync"
	"time"
)

// Window allows at most Max events per key in each Period.
type Window struct {
	max    int
	period time.Duration
	now    func() time.Time

	mu      sync.Mutex
	buckets map[string]*bucket
}

type bucket struct {
	start time.Time
	n     int
}

// sweepAt bounds memory: past this many keys, expired buckets are dropped.
const sweepAt = 4096

// New returns a Window. now may be nil to use time.Now.
func New(max int, period time.Duration, now func() time.Time) *Window {
	if now == nil {
		now = time.Now
	}
	return &Window{max: max, period: period, now: now, buckets: map[string]*bucket{}}
}

// current returns the live bucket for key, resetting it when its window ended.
// The caller holds w.mu.
func (w *Window) current(key string) *bucket {
	now := w.now()
	if len(w.buckets) >= sweepAt {
		for k, b := range w.buckets {
			if now.Sub(b.start) >= w.period {
				delete(w.buckets, k)
			}
		}
	}
	b := w.buckets[key]
	if b == nil || now.Sub(b.start) >= w.period {
		b = &bucket{start: now}
		w.buckets[key] = b
	}
	return b
}

// Allow counts one event and reports whether it is within the budget.
func (w *Window) Allow(key string) bool {
	w.mu.Lock()
	defer w.mu.Unlock()
	b := w.current(key)
	b.n++
	return b.n <= w.max
}

// Fail counts one failure without checking it.
func (w *Window) Fail(key string) {
	w.mu.Lock()
	defer w.mu.Unlock()
	w.current(key).n++
}

// Blocked reports whether the key used up its budget, without counting.
func (w *Window) Blocked(key string) bool {
	w.mu.Lock()
	defer w.mu.Unlock()
	return w.current(key).n >= w.max
}

// RetryAfter returns how long until the key's window resets.
func (w *Window) RetryAfter(key string) time.Duration {
	w.mu.Lock()
	defer w.mu.Unlock()
	b := w.current(key)
	d := w.period - w.now().Sub(b.start)
	if d < time.Second {
		d = time.Second
	}
	return d
}
