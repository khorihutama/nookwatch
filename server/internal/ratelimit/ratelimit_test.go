package ratelimit

import (
	"fmt"
	"sync"
	"testing"
	"time"
)

type fakeClock struct{ t time.Time }

func (c *fakeClock) now() time.Time { return c.t }

func TestAllowWithinBudgetThenBlocks(t *testing.T) {
	c := &fakeClock{t: time.Unix(0, 0)}
	w := New(3, time.Minute, c.now)
	for i := range 3 {
		if !w.Allow("ip") {
			t.Fatalf("hit %d blocked too early", i+1)
		}
	}
	if w.Allow("ip") {
		t.Fatal("fourth hit should be blocked")
	}
	if !w.Allow("other") {
		t.Fatal("keys must not share a budget")
	}
	c.t = c.t.Add(time.Minute)
	if !w.Allow("ip") {
		t.Fatal("budget should reset after the window")
	}
}

func TestFailureBudget(t *testing.T) {
	c := &fakeClock{t: time.Unix(0, 0)}
	w := New(5, 5*time.Minute, c.now)
	for range 4 {
		w.Fail("ip")
	}
	if w.Blocked("ip") {
		t.Fatal("4 failures must not block a budget of 5")
	}
	w.Fail("ip")
	if !w.Blocked("ip") {
		t.Fatal("5 failures must block")
	}
	if got := w.RetryAfter("ip"); got != 5*time.Minute {
		t.Fatalf("RetryAfter = %v", got)
	}
	c.t = c.t.Add(5 * time.Minute)
	if w.Blocked("ip") {
		t.Fatal("block should lift after the window")
	}
}

func TestSweepDropsExpiredKeys(t *testing.T) {
	c := &fakeClock{t: time.Unix(0, 0)}
	w := New(1, time.Second, c.now)
	for i := range sweepAt {
		w.Allow(fmt.Sprint(i))
	}
	c.t = c.t.Add(2 * time.Second)
	w.Allow("fresh")
	if n := len(w.buckets); n != 1 {
		t.Fatalf("%d buckets kept after sweep, want 1", n)
	}
}

func TestConcurrentUse(t *testing.T) {
	w := New(100, time.Hour, nil)
	var wg sync.WaitGroup
	var mu sync.Mutex
	allowed := 0
	for range 20 {
		wg.Go(func() {
			for range 10 {
				if w.Allow("k") {
					mu.Lock()
					allowed++
					mu.Unlock()
				}
			}
		})
	}
	wg.Wait()
	if allowed != 100 {
		t.Fatalf("allowed %d, want exactly 100", allowed)
	}
}
