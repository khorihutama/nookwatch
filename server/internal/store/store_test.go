package store

import (
	"context"
	"errors"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

type clock struct {
	mu sync.Mutex
	t  time.Time
}

func (c *clock) now() time.Time      { c.mu.Lock(); defer c.mu.Unlock(); return c.t }
func (c *clock) add(d time.Duration) { c.mu.Lock(); c.t = c.t.Add(d); c.mu.Unlock() }

func open(t *testing.T) (*Store, *clock) {
	t.Helper()
	s, err := Open(filepath.Join(t.TempDir(), "nw.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.Close() })
	c := &clock{t: time.Date(2026, 12, 12, 21, 0, 0, 0, time.UTC)}
	s.SetClock(c.now)
	return s, c
}

var ctx = context.Background()

func camera(t *testing.T, s *Store) (Device, string) {
	t.Helper()
	d, tok, err := s.CreateCamera(ctx, "Kamar bayi", "HP lama")
	if err != nil {
		t.Fatal(err)
	}
	return d, tok
}

func TestCameraTokenAuthenticates(t *testing.T) {
	s, _ := open(t)
	cam, tok := camera(t, s)
	got, err := s.Authenticate(ctx, tok)
	if err != nil || got.ID != cam.ID || got.Role != RoleCamera {
		t.Fatalf("Authenticate = %+v, %v", got, err)
	}
	for _, bad := range []string{"", "nw1." + cam.ID + ".wrong", tok + "x", strings.Replace(tok, cam.ID, "dev_0000", 1)} {
		if _, err := s.Authenticate(ctx, bad); !errors.Is(err, ErrUnauthorized) {
			t.Errorf("Authenticate(%q) err = %v, want ErrUnauthorized", bad, err)
		}
	}
}

func TestTokensAreNotStoredInClear(t *testing.T) {
	s, _ := open(t)
	_, tok := camera(t, s)
	var n int
	if err := s.db.QueryRow(`SELECT COUNT(*) FROM devices WHERE token_hash = ? OR CAST(token_hash AS TEXT) LIKE ?`, tok, "%"+tok[len(tok)-20:]+"%").Scan(&n); err != nil {
		t.Fatal(err)
	}
	if n != 0 {
		t.Fatal("token found in clear text in the database")
	}
}

func TestPairWithCodeThenReplayFails(t *testing.T) {
	s, _ := open(t)
	cam, _ := camera(t, s)
	p, err := s.CreatePairing(ctx, cam, 120*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	if len(p.Code) != 6 || len(p.Secret) < 40 {
		t.Fatalf("weak pairing material: %+v", p)
	}
	r, err := s.RedeemCode(ctx, p.Code, "iPhone · Safari")
	if err != nil {
		t.Fatal(err)
	}
	if r.Device.Role != RoleViewer || r.Device.RoomID != cam.RoomID || r.Room.Name != "Kamar bayi" {
		t.Fatalf("unexpected redeem result %+v", r)
	}
	if _, err := s.Authenticate(ctx, r.Token); err != nil {
		t.Fatalf("viewer token does not work: %v", err)
	}
	if _, err := s.RedeemCode(ctx, p.Code, "Kedua"); !errors.Is(err, ErrPairingUsed) {
		t.Fatalf("replayed code err = %v, want ErrPairingUsed", err)
	}
	if _, err := s.RedeemSecret(ctx, p.ID, p.Secret, "Ketiga"); !errors.Is(err, ErrPairingUsed) {
		t.Fatalf("replayed QR err = %v, want ErrPairingUsed", err)
	}
}

func TestExpiredPairingIsRejected(t *testing.T) {
	s, c := open(t)
	cam, _ := camera(t, s)
	p, err := s.CreatePairing(ctx, cam, 120*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	c.add(121 * time.Second)
	if _, err := s.RedeemCode(ctx, p.Code, "Telat"); !errors.Is(err, ErrPairingExpired) {
		t.Fatalf("code err = %v, want ErrPairingExpired", err)
	}
	if _, err := s.RedeemSecret(ctx, p.ID, p.Secret, "Telat"); !errors.Is(err, ErrPairingExpired) {
		t.Fatalf("QR err = %v, want ErrPairingExpired", err)
	}
}

func TestNewPairingClosesTheOldOne(t *testing.T) {
	s, _ := open(t)
	cam, _ := camera(t, s)
	old, _ := s.CreatePairing(ctx, cam, 120*time.Second)
	fresh, err := s.CreatePairing(ctx, cam, 120*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := s.RedeemSecret(ctx, old.ID, old.Secret, "Lama"); !errors.Is(err, ErrPairingExpired) {
		t.Fatalf("old pairing err = %v, want ErrPairingExpired", err)
	}
	if _, err := s.RedeemSecret(ctx, fresh.ID, fresh.Secret, "Baru"); err != nil {
		t.Fatalf("fresh pairing: %v", err)
	}
}

func TestWrongQRSecretBurnsThePairing(t *testing.T) {
	s, _ := open(t)
	cam, _ := camera(t, s)
	p, _ := s.CreatePairing(ctx, cam, 120*time.Second)
	for i := range maxSecretAttempts {
		r, err := s.RedeemSecret(ctx, p.ID, "guess", "Penyerang")
		if !errors.Is(err, ErrPairingInvalid) {
			t.Fatalf("attempt %d err = %v", i, err)
		}
		if r.Room.ID != cam.RoomID {
			t.Fatalf("failed attempt should name the room for the audit, got %q", r.Room.ID)
		}
	}
	if _, err := s.RedeemSecret(ctx, p.ID, p.Secret, "Pemilik"); !errors.Is(err, ErrPairingExpired) {
		t.Fatalf("burned pairing err = %v, want ErrPairingExpired", err)
	}
}

func TestRedeemRejectsBadInput(t *testing.T) {
	s, _ := open(t)
	for _, code := range []string{"", "12345", "1234567", "12a456", "000000"} {
		if _, err := s.RedeemCode(ctx, code, "Viewer"); !errors.Is(err, ErrPairingInvalid) {
			t.Errorf("code %q err = %v", code, err)
		}
	}
	if _, err := s.RedeemSecret(ctx, "pair_unknown", "x", "Viewer"); !errors.Is(err, ErrPairingInvalid) {
		t.Errorf("unknown pairing err = %v", err)
	}
	if _, err := s.RedeemCode(ctx, "123456", " "); !errors.Is(err, ErrBadName) {
		t.Errorf("blank name err = %v", err)
	}
}

func TestConcurrentRedeemPairsOnce(t *testing.T) {
	s, _ := open(t)
	cam, _ := camera(t, s)
	p, _ := s.CreatePairing(ctx, cam, 120*time.Second)
	var wg sync.WaitGroup
	var mu sync.Mutex
	ok := 0
	for range 8 {
		wg.Go(func() {
			if _, err := s.RedeemCode(ctx, p.Code, "Balapan"); err == nil {
				mu.Lock()
				ok++
				mu.Unlock()
			}
		})
	}
	wg.Wait()
	if ok != 1 {
		t.Fatalf("%d redeems succeeded, want exactly 1", ok)
	}
}

func TestViewerCannotOpenPairing(t *testing.T) {
	s, _ := open(t)
	cam, _ := camera(t, s)
	p, _ := s.CreatePairing(ctx, cam, time.Minute)
	r, _ := s.RedeemCode(ctx, p.Code, "Viewer")
	if _, err := s.CreatePairing(ctx, r.Device, time.Minute); !errors.Is(err, ErrUnauthorized) {
		t.Fatalf("viewer CreatePairing err = %v", err)
	}
}

func TestRevokeIsScopedToTheRoom(t *testing.T) {
	s, _ := open(t)
	camA, _ := camera(t, s)
	camB, _ := camera(t, s)
	pA, _ := s.CreatePairing(ctx, camA, time.Minute)
	vA, _ := s.RedeemCode(ctx, pA.Code, "Viewer A")

	if _, err := s.Device(ctx, camB.RoomID, vA.Device.ID); !errors.Is(err, ErrNotFound) {
		t.Fatalf("cross-room lookup err = %v, want ErrNotFound", err)
	}
	changed, err := s.Revoke(ctx, camB.RoomID, []string{vA.Device.ID})
	if err != nil || len(changed) != 0 {
		t.Fatalf("cross-room revoke changed %d devices, err %v", len(changed), err)
	}
	changed, err = s.Revoke(ctx, camA.RoomID, []string{vA.Device.ID})
	if err != nil || len(changed) != 1 || !changed[0].Revoked() {
		t.Fatalf("revoke = %+v, %v", changed, err)
	}
	if _, err := s.Authenticate(ctx, vA.Token); !errors.Is(err, ErrRevoked) {
		t.Fatalf("revoked token err = %v, want ErrRevoked", err)
	}
	again, _ := s.Revoke(ctx, camA.RoomID, []string{vA.Device.ID})
	if len(again) != 0 {
		t.Fatal("revoking twice should change nothing")
	}
}

func TestAuditIsAppendOnly(t *testing.T) {
	s, _ := open(t)
	cam, _ := camera(t, s)
	if err := s.Append(ctx, Event{RoomID: cam.RoomID, DeviceID: cam.ID, Event: EvPairCreated, Detail: "iPhone"}); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(`UPDATE audit_events SET detail = 'x'`); err == nil || !strings.Contains(err.Error(), "append-only") {
		t.Fatalf("UPDATE err = %v, want append-only abort", err)
	}
	if _, err := s.db.Exec(`DELETE FROM audit_events`); err == nil || !strings.Contains(err.Error(), "append-only") {
		t.Fatalf("DELETE err = %v, want append-only abort", err)
	}
	evs, err := s.Audit(ctx, cam.RoomID, 10)
	if err != nil || len(evs) != 1 || evs[0].Detail != "iPhone" {
		t.Fatalf("Audit = %+v, %v", evs, err)
	}
	other, _ := camera(t, s)
	if evs, _ := s.Audit(ctx, other.RoomID, 10); len(evs) != 0 {
		t.Fatal("audit leaked events of another room")
	}
}

func TestCleanName(t *testing.T) {
	for in, want := range map[string]string{"  HP kerja ": "HP kerja", "iPhone · Safari": "iPhone · Safari"} {
		if got, err := CleanName(in); err != nil || got != want {
			t.Errorf("CleanName(%q) = %q, %v", in, got, err)
		}
	}
	for _, bad := range []string{"", "   ", strings.Repeat("a", 41), "a\nb", "a\x00b", "a‮b"} {
		if _, err := CleanName(bad); !errors.Is(err, ErrBadName) {
			t.Errorf("CleanName(%q) accepted", bad)
		}
	}
}
