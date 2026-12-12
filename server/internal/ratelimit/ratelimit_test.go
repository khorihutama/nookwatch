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

func TestSweepCooldownAndHardCap(t *testing.T) {
	c := &fakeClock{t: time.Unix(1000, 0)}
	w := New(2, 5*time.Minute, c.now)

	start := time.Now()
	const total = maxBuckets + 4000
	allowed := 0
	for i := range total {
		if w.Allow(fmt.Sprintf("k-%d", i)) {
			allowed++
		}
	}
	if elapsed := time.Since(start); elapsed > 2*time.Second {
		t.Fatalf("burst of %d unique keys took %v (possible O(N^2) regression)", total, elapsed)
	}
	if got := w.Len(); got != maxBuckets {
		t.Fatalf("len(buckets) = %d, want hard cap %d", got, maxBuckets)
	}
	if allowed != maxBuckets {
		t.Fatalf("allowed = %d, want %d (unknown keys must fail closed once full)", allowed, maxBuckets)
	}
	if w.Allow("brand-new-key") {
		t.Fatal("unknown key must fail closed while saturated")
	}
	// Existing key within budget still works.
	if !w.Allow("k-0") {
		t.Fatal("existing key within budget should still be allowed")
	}

	// Once the window expires and sweep cooldown elapses, fresh keys succeed again.
	c.t = c.t.Add(5*time.Minute + time.Second)
	if !w.Allow("after-expiry") {
		t.Fatal("fresh key should be allowed after expiry sweep")
	}
	if got := w.Len(); got != 1 {
		t.Fatalf("len(buckets) after expiry sweep = %d, want 1", got)
	}
}

func TestBlockedDoesNotAllocateBuckets(t *testing.T) {
	c := &fakeClock{t: time.Unix(0, 0)}
	w := New(3, time.Minute, c.now)
	for i := range 5000 {
		if w.Blocked(fmt.Sprintf("clean-%d", i)) {
			t.Fatalf("clean key %d reported blocked", i)
		}
	}
	if got := w.Len(); got != 0 {
		t.Fatalf("Blocked allocated %d buckets, want 0", got)
	}
}

func TestNormalizeIPGroupsIPv6Prefix64(t *testing.T) {
	a := NormalizeIP("2001:db8:abcd:1234::1")
	b := NormalizeIP("2001:db8:abcd:1234:ffff:eeee:dddd:cccc")
	other := NormalizeIP("2001:db8:abcd:1235::1")
	if a != "2001:db8:abcd:1234::/64" || a != b {
		t.Fatalf("IPv6 /64 normalization failed: a=%q b=%q", a, b)
	}
	if a == other {
		t.Fatalf("distinct /64 subnets collided: %q == %q", a, other)
	}
	if got := NormalizeIP("::ffff:192.0.2.10"); got != "192.0.2.10" {
		t.Fatalf("IPv4-mapped IPv6 = %q, want 192.0.2.10", got)
	}
	if got := NormalizeIP("::1"); got != "::1" {
		t.Fatalf("IPv6 loopback = %q, want ::1", got)
	}
	if got := NormalizeIP("dev_abc"); got != "dev_abc" {
		t.Fatalf("non-IP key altered: %q", got)
	}
}
