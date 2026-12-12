package api

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/khorihutama/nookwatch/server/internal/config"
	"github.com/khorihutama/nookwatch/server/internal/ratelimit"
	"github.com/khorihutama/nookwatch/server/internal/signal"
	"github.com/khorihutama/nookwatch/server/internal/store"
	"github.com/khorihutama/nookwatch/server/internal/turn"
)

type syncBuf struct {
	mu sync.Mutex
	b  bytes.Buffer
}

func (s *syncBuf) Write(p []byte) (int, error) { s.mu.Lock(); defer s.mu.Unlock(); return s.b.Write(p) }
func (s *syncBuf) String() string              { s.mu.Lock(); defer s.mu.Unlock(); return s.b.String() }

type fixture struct {
	t    *testing.T
	st   *store.Store
	dir  string
	srv  *httptest.Server
	logs *syncBuf
	now  atomic.Int64 // unix milliseconds
}

func (f *fixture) advance(d time.Duration) { f.now.Add(d.Milliseconds()) }

type failingProvider struct{}

func (failingProvider) Name() string       { return "metered" }
func (failingProvider) TTL() time.Duration { return time.Hour }
func (failingProvider) ICEServers(context.Context, string) ([]turn.ICEServer, error) {
	return nil, errors.New("turn: provider request failed")
}

func setup(t *testing.T, mutate func(*config.Config, *Limits, *turn.Provider)) *fixture {
	t.Helper()
	dir := t.TempDir()
	st, err := store.Open(filepath.Join(dir, "nw.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { st.Close() })
	f := &fixture{t: t, st: st, dir: dir, logs: &syncBuf{}}
	f.now.Store(time.Date(2026, 12, 12, 21, 0, 0, 0, time.UTC).UnixMilli())
	st.SetClock(func() time.Time { return time.UnixMilli(f.now.Load()) })

	cfg, err := config.Load(func(string) string { return "" })
	if err != nil {
		t.Fatal(err)
	}
	cfg.AllowedOrigins = []string{"https://viewer.example"}
	cfg.PublicURL = "https://nook.example"
	limits := DefaultLimits()
	prov, _ := turn.New(turn.Config{}, nil)
	if mutate != nil {
		mutate(&cfg, &limits, &prov)
	}
	log := slog.New(slog.NewTextHandler(f.logs, &slog.HandlerOptions{Level: slog.LevelDebug}))
	hub := signal.NewHub(st, log)
	f.srv = httptest.NewServer(New(cfg, st, hub, prov, limits, log).Handler())
	t.Cleanup(f.srv.Close)
	return f
}

type resp struct {
	status int
	header http.Header
	body   map[string]any
	raw    string
}

func (f *fixture) do(method, path, tok string, body any, hdr ...string) resp {
	f.t.Helper()
	var rd io.Reader
	if body != nil {
		if s, ok := body.(string); ok {
			rd = strings.NewReader(s)
		} else {
			b, _ := json.Marshal(body)
			rd = bytes.NewReader(b)
		}
	}
	req, _ := http.NewRequest(method, f.srv.URL+path, rd)
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if tok != "" {
		req.Header.Set("Authorization", "Bearer "+tok)
	}
	for i := 0; i+1 < len(hdr); i += 2 {
		req.Header.Set(hdr[i], hdr[i+1])
	}
	res, err := f.srv.Client().Do(req)
	if err != nil {
		f.t.Fatal(err)
	}
	defer res.Body.Close()
	data, _ := io.ReadAll(res.Body)
	out := resp{status: res.StatusCode, header: res.Header, raw: string(data)}
	_ = json.Unmarshal(data, &out.body)
	return out
}

func (r resp) str(k string) string { s, _ := r.body[k].(string); return s }
func (r resp) errCode() string {
	e, _ := r.body["error"].(map[string]any)
	s, _ := e["code"].(string)
	return s
}

func (f *fixture) camera() (string, string) {
	f.t.Helper()
	r := f.do("POST", "/api/v1/cameras", "", map[string]string{"room_name": "Kamar bayi", "device_name": "HP lama"})
	if r.status != http.StatusCreated {
		f.t.Fatalf("register camera: %d %s", r.status, r.raw)
	}
	return r.str("token"), r.str("room_id")
}

func (f *fixture) pairing(camTok string) resp {
	f.t.Helper()
	r := f.do("POST", "/api/v1/pairings", camTok, map[string]string{})
	if r.status != http.StatusCreated {
		f.t.Fatalf("create pairing: %d %s", r.status, r.raw)
	}
	return r
}

func (f *fixture) viewer(camTok, name string) (tok, id string) {
	f.t.Helper()
	p := f.pairing(camTok)
	r := f.do("POST", "/api/v1/pairings/redeem", "", map[string]string{"code": p.str("code"), "device_name": name})
	if r.status != http.StatusCreated {
		f.t.Fatalf("redeem: %d %s", r.status, r.raw)
	}
	return r.str("token"), r.str("device_id")
}

func TestHealthzIsOpenToAnyOrigin(t *testing.T) {
	f := setup(t, nil)
	r := f.do("GET", "/healthz", "", nil, "Origin", "https://anywhere.example")
	if r.status != 200 || r.str("status") != "ok" || r.header.Get("Access-Control-Allow-Origin") != "*" {
		t.Fatalf("healthz = %d %v %v", r.status, r.body, r.header)
	}
	for _, h := range []string{"Content-Security-Policy", "X-Content-Type-Options", "Referrer-Policy", "X-Frame-Options"} {
		if r.header.Get(h) == "" {
			t.Errorf("missing header %s", h)
		}
	}
}

func TestCORSAllowsOnlyListedOrigins(t *testing.T) {
	f := setup(t, nil)
	camTok, _ := f.camera()
	r := f.do("GET", "/api/v1/me", camTok, nil, "Origin", "https://evil.example")
	if r.status != http.StatusForbidden || r.errCode() != "origin_not_allowed" {
		t.Fatalf("foreign origin = %d %s", r.status, r.raw)
	}
	r = f.do("GET", "/api/v1/me", camTok, nil, "Origin", "https://viewer.example")
	if r.status != 200 || r.header.Get("Access-Control-Allow-Origin") != "https://viewer.example" {
		t.Fatalf("listed origin = %d %v", r.status, r.header)
	}
	r = f.do("OPTIONS", "/api/v1/devices", "", nil, "Origin", "https://viewer.example", "Access-Control-Request-Method", "DELETE")
	if r.status != http.StatusNoContent || !strings.Contains(r.header.Get("Access-Control-Allow-Methods"), "DELETE") {
		t.Fatalf("preflight = %d %v", r.status, r.header)
	}
}

func TestEnrollTokenGatesCameraRegistration(t *testing.T) {
	enroll := strings.Repeat("e", 32)
	f := setup(t, func(c *config.Config, _ *Limits, _ *turn.Provider) { c.EnrollToken = enroll })
	body := map[string]string{"room_name": "Kamar", "device_name": "HP"}
	if r := f.do("POST", "/api/v1/cameras", "", body); r.status != http.StatusUnauthorized {
		t.Fatalf("no enroll token = %d", r.status)
	}
	if r := f.do("POST", "/api/v1/cameras", "", body, "X-Nookwatch-Enroll", "wrong"); r.status != http.StatusUnauthorized {
		t.Fatalf("wrong enroll token = %d", r.status)
	}
	if r := f.do("POST", "/api/v1/cameras", "", body, "X-Nookwatch-Enroll", enroll); r.status != http.StatusCreated {
		t.Fatalf("right enroll token = %d %s", r.status, r.raw)
	}
}

func TestRegistrationIsRateLimited(t *testing.T) {
	f := setup(t, func(_ *config.Config, l *Limits, _ *turn.Provider) { l.Register = ratelimit.New(2, time.Hour, nil) })
	f.camera()
	f.camera()
	r := f.do("POST", "/api/v1/cameras", "", map[string]string{"room_name": "A", "device_name": "B"})
	if r.status != http.StatusTooManyRequests || r.header.Get("Retry-After") == "" {
		t.Fatalf("third registration = %d", r.status)
	}
}

func TestPairingByQRAndCodeIsSingleUse(t *testing.T) {
	f := setup(t, nil)
	camTok, roomID := f.camera()
	p := f.pairing(camTok)
	if p.body["ttl_seconds"].(float64) != 120 || !strings.HasPrefix(p.str("qr_uri"), "nookwatch://pair?") ||
		!strings.Contains(p.str("qr_uri"), "s=https%3A%2F%2Fnook.example") || len(p.str("code")) != 6 {
		t.Fatalf("pairing = %v", p.body)
	}
	r := f.do("POST", "/api/v1/pairings/redeem", "", map[string]string{"pairing_id": p.str("pairing_id"), "secret": p.str("secret"), "device_name": "iPhone"})
	if r.status != http.StatusCreated || r.str("room_id") != roomID || r.str("role") != "viewer" {
		t.Fatalf("QR redeem = %d %s", r.status, r.raw)
	}
	// Replay of QR and of the code is refused.
	r = f.do("POST", "/api/v1/pairings/redeem", "", map[string]string{"pairing_id": p.str("pairing_id"), "secret": p.str("secret"), "device_name": "Lagi"})
	if r.status != http.StatusGone || r.errCode() != "pairing_used" {
		t.Fatalf("QR replay = %d %s", r.status, r.raw)
	}
	r = f.do("POST", "/api/v1/pairings/redeem", "", map[string]string{"code": p.str("code"), "device_name": "Lagi"})
	if r.status != http.StatusGone || r.errCode() != "pairing_used" {
		t.Fatalf("code replay = %d %s", r.status, r.raw)
	}
}

func TestExpiredPairingIsRefused(t *testing.T) {
	f := setup(t, nil)
	camTok, _ := f.camera()
	p := f.pairing(camTok)
	f.advance(121 * time.Second)
	r := f.do("POST", "/api/v1/pairings/redeem", "", map[string]string{"code": p.str("code"), "device_name": "Telat"})
	if r.status != http.StatusGone || r.errCode() != "pairing_expired" {
		t.Fatalf("expired code = %d %s", r.status, r.raw)
	}
}

func TestOnlyTheCameraOpensPairings(t *testing.T) {
	f := setup(t, nil)
	camTok, _ := f.camera()
	vTok, _ := f.viewer(camTok, "Viewer")
	if r := f.do("POST", "/api/v1/pairings", vTok, map[string]string{}); r.status != http.StatusForbidden {
		t.Fatalf("viewer opened a pairing: %d", r.status)
	}
	if r := f.do("POST", "/api/v1/pairings", "", map[string]string{}); r.status != http.StatusUnauthorized {
		t.Fatalf("anonymous pairing: %d", r.status)
	}
}

func TestRedeemBruteForceIsBlockedPerIP(t *testing.T) {
	f := setup(t, nil)
	camTok, _ := f.camera()
	p := f.pairing(camTok)
	wrong := "000000"
	if p.str("code") == wrong {
		wrong = "000001"
	}
	for i := range 5 {
		r := f.do("POST", "/api/v1/pairings/redeem", "", map[string]string{"code": wrong, "device_name": "Tebak"})
		if r.status != http.StatusBadRequest || r.errCode() != "pairing_invalid" {
			t.Fatalf("attempt %d = %d %s", i, r.status, r.raw)
		}
	}
	// Even the right code is refused while the IP is blocked.
	r := f.do("POST", "/api/v1/pairings/redeem", "", map[string]string{"code": p.str("code"), "device_name": "Tebak"})
	if r.status != http.StatusTooManyRequests {
		t.Fatalf("sixth attempt = %d, want 429", r.status)
	}
}

func TestRedeemGlobalFailureBudget(t *testing.T) {
	f := setup(t, func(_ *config.Config, l *Limits, _ *turn.Provider) {
		l.RedeemGlobalFail = ratelimit.New(3, 5*time.Minute, nil)
	})
	for range 3 {
		f.do("POST", "/api/v1/pairings/redeem", "", map[string]string{"code": "000000", "device_name": "X"})
	}
	if r := f.do("POST", "/api/v1/pairings/redeem", "", map[string]string{"code": "000000", "device_name": "X"}); r.status != http.StatusTooManyRequests {
		t.Fatalf("global budget not enforced: %d", r.status)
	}
}

func TestRedeemRejectsUnknownFieldsAndMixedForms(t *testing.T) {
	f := setup(t, nil)
	for _, body := range []string{
		`{"code":"123456","device_name":"X","turn_credential":"canary"}`,
		`{"code":"123456","pairing_id":"pair_x","secret":"s","device_name":"X"}`,
		`{"pairing_id":"pair_x","device_name":"X"}`,
		`{"device_name":"X"}`,
		`{"code":"123456","device_name":"X"} {}`,
		`[]`,
	} {
		if r := f.do("POST", "/api/v1/pairings/redeem", "", body); r.status != http.StatusBadRequest {
			t.Errorf("%s = %d", body, r.status)
		}
	}
	req, _ := http.NewRequest("POST", f.srv.URL+"/api/v1/pairings/redeem", strings.NewReader(`{"code":"123456","device_name":"X"}`))
	req.Header.Set("Content-Type", "text/plain")
	res, _ := f.srv.Client().Do(req)
	if res.StatusCode != http.StatusUnsupportedMediaType {
		t.Errorf("text/plain = %d", res.StatusCode)
	}
	res.Body.Close()
}

func TestDevicesRevokeAndCrossRoomIsolation(t *testing.T) {
	f := setup(t, nil)
	camTok, _ := f.camera()
	v1Tok, v1ID := f.viewer(camTok, "Satu")
	_, v2ID := f.viewer(camTok, "Dua")
	otherCam, _ := f.camera()
	_, foreignID := f.viewer(otherCam, "Asing")

	r := f.do("GET", "/api/v1/devices", v1Tok, nil)
	devs := r.body["devices"].([]any)
	if r.status != 200 || len(devs) != 3 || r.body["limit"].(float64) != 2 {
		t.Fatalf("devices = %d %s", r.status, r.raw)
	}
	if strings.Contains(r.raw, foreignID) || strings.Contains(r.raw, "token") {
		t.Fatalf("device list leaks: %s", r.raw)
	}

	if r := f.do("DELETE", "/api/v1/devices/"+foreignID, v1Tok, nil); r.status != http.StatusNotFound {
		t.Fatalf("cross-room revoke = %d", r.status)
	}
	me := f.do("GET", "/api/v1/me", camTok, nil)
	camID := me.body["device"].(map[string]any)["id"].(string)
	if r := f.do("DELETE", "/api/v1/devices/"+camID, v1Tok, nil); r.status != http.StatusForbidden {
		t.Fatalf("viewer revoked camera: %d", r.status)
	}
	if r := f.do("DELETE", "/api/v1/devices/"+v2ID, v1Tok, nil); r.status != 200 || r.body["revoked"].(float64) != 1 {
		t.Fatalf("revoke v2 = %d %s", r.status, r.raw)
	}
	// Revoke everything left from the camera; v1's token dies.
	if r := f.do("POST", "/api/v1/devices/revoke-all", camTok, map[string]string{}); r.status != 200 || r.body["revoked"].(float64) != 1 {
		t.Fatalf("revoke-all = %d %s", r.status, r.raw)
	}
	r = f.do("GET", "/api/v1/me", v1Tok, nil)
	if r.status != http.StatusUnauthorized || r.errCode() != "session_revoked" {
		t.Fatalf("revoked token = %d %s", r.status, r.raw)
	}
	_ = v1ID
}

func TestAuditIsScopedAndCarriesNoSecrets(t *testing.T) {
	f := setup(t, nil)
	camTok, _ := f.camera()
	p := f.pairing(camTok)
	vTok, _ := f.viewer(camTok, "iPhone")
	f.do("POST", "/api/v1/pairings/redeem", "", map[string]string{"code": "999999", "device_name": "Tebak"})
	other, _ := f.camera()

	r := f.do("GET", "/api/v1/audit?limit=50", vTok, nil)
	var names []string
	for _, e := range r.body["events"].([]any) {
		names = append(names, e.(map[string]any)["event"].(string))
	}
	joined := strings.Join(names, ",")
	for _, want := range []string{store.EvCameraRegistered, store.EvPairingOpened, store.EvPairCreated} {
		if !strings.Contains(joined, want) {
			t.Errorf("audit missing %s: %s", want, joined)
		}
	}
	for _, secret := range []string{camTok, vTok, other, p.str("secret"), p.str("code")} {
		if strings.Contains(r.raw, secret) {
			t.Fatalf("audit response leaks a secret")
		}
	}
	if r := f.do("GET", "/api/v1/audit", other, nil); strings.Contains(r.raw, "iPhone") {
		t.Fatal("audit leaks another room")
	}
}

func TestICEConfigFromProvider(t *testing.T) {
	f := setup(t, func(_ *config.Config, l *Limits, _ *turn.Provider) { l.ICE = ratelimit.New(2, time.Minute, nil) })
	camTok, _ := f.camera()
	r := f.do("GET", "/api/v1/ice-config?turn_credential=byo-canary-91c2", camTok, nil)
	if r.status != 200 || r.str("provider") != "stun-only" || r.header.Get("Cache-Control") != "no-store" {
		t.Fatalf("ice-config = %d %s", r.status, r.raw)
	}
	if !strings.Contains(r.raw, turn.DefaultSTUN) || strings.Contains(r.raw, "byo-canary") {
		t.Fatalf("ice-config body = %s", r.raw)
	}
	f.do("GET", "/api/v1/ice-config", camTok, nil)
	if r := f.do("GET", "/api/v1/ice-config", camTok, nil); r.status != http.StatusTooManyRequests {
		t.Fatalf("third ICE issue = %d, want 429", r.status)
	}
	if r := f.do("GET", "/api/v1/ice-config", "", nil); r.status != http.StatusUnauthorized {
		t.Fatalf("anonymous ICE = %d", r.status)
	}
}

func TestICEProviderFailureIsAGatewayError(t *testing.T) {
	f := setup(t, func(_ *config.Config, _ *Limits, p *turn.Provider) { *p = failingProvider{} })
	camTok, _ := f.camera()
	if r := f.do("GET", "/api/v1/ice-config", camTok, nil); r.status != http.StatusBadGateway || r.errCode() != "ice_unavailable" {
		t.Fatalf("failing provider = %d %s", r.status, r.raw)
	}
}

func TestBadTokensBlockTheIP(t *testing.T) {
	f := setup(t, func(_ *config.Config, l *Limits, _ *turn.Provider) {
		l.AuthFailures = ratelimit.New(3, time.Minute, nil)
	})
	for range 3 {
		if r := f.do("GET", "/api/v1/me", "nw1.dev_x.nope", nil); r.status != http.StatusUnauthorized {
			t.Fatalf("bad token = %d", r.status)
		}
	}
	camTok, _ := f.camera()
	if r := f.do("GET", "/api/v1/me", camTok, nil); r.status != http.StatusTooManyRequests {
		t.Fatalf("blocked IP got %d", r.status)
	}
}

// TestNoSecretsInLogsOrDatabase runs a full session and then searches the
// log output and every database file for tokens, pairing material and a
// BYO-TURN canary that a client tried to send.
func TestNoSecretsInLogsOrDatabase(t *testing.T) {
	f := setup(t, nil)
	camTok, _ := f.camera()
	p := f.pairing(camTok)
	r := f.do("POST", "/api/v1/pairings/redeem", "", map[string]string{"pairing_id": p.str("pairing_id"), "secret": p.str("secret"), "device_name": "Viewer"})
	vTok := r.str("token")
	const canary = "byo-turn-canary-5d1e"
	f.do("GET", "/api/v1/ice-config?username="+canary+"&credential="+canary, vTok, nil)
	f.do("POST", "/api/v1/pairings/redeem", "", `{"code":"123456","device_name":"X","credential":"`+canary+`"}`)
	f.do("GET", "/api/v1/devices", vTok, nil, "X-Turn-Credential", canary)

	f.st.Close()
	secrets := map[string]string{"camera token": camTok, "viewer token": vTok, "QR secret": p.str("secret"), "canary": canary}
	logs := f.logs.String()
	files, _ := filepath.Glob(filepath.Join(f.dir, "nw.db*"))
	for name, s := range secrets {
		if strings.Contains(logs, s) {
			t.Errorf("%s found in logs", name)
		}
		for _, file := range files {
			data, _ := os.ReadFile(file)
			if bytes.Contains(data, []byte(s)) {
				t.Errorf("%s found in %s", name, filepath.Base(file))
			}
		}
	}
	if !strings.Contains(logs, "path=/api/v1/ice-config") {
		t.Fatal("request log missing: the search above proves nothing")
	}
}

func TestStaticSelfHost(t *testing.T) {
	dir := t.TempDir()
	os.MkdirAll(filepath.Join(dir, "assets"), 0o755)
	os.WriteFile(filepath.Join(dir, "index.html"), []byte("<!doctype html><title>Nookwatch</title>"), 0o644)
	os.WriteFile(filepath.Join(dir, "assets", "app-1a2b.js"), []byte("console.log(1)"), 0o644)
	f := setup(t, func(c *config.Config, _ *Limits, _ *turn.Provider) { c.StaticDir = dir })

	if r := f.do("GET", "/", "", nil); r.status != 200 || !strings.Contains(r.raw, "Nookwatch") || r.header.Get("Cache-Control") != "no-cache" {
		t.Fatalf("index = %d %v", r.status, r.header)
	}
	if r := f.do("GET", "/pairing", "", nil); r.status != 200 || !strings.Contains(r.raw, "Nookwatch") {
		t.Fatalf("SPA fallback = %d", r.status)
	}
	if r := f.do("GET", "/assets/app-1a2b.js", "", nil); r.status != 200 || !strings.Contains(r.header.Get("Cache-Control"), "immutable") {
		t.Fatalf("asset = %d %v", r.status, r.header)
	}
	if r := f.do("GET", "/assets/", "", nil); r.status != http.StatusNotFound {
		t.Fatalf("directory listing = %d", r.status)
	}
	if r := f.do("GET", "/missing.js", "", nil); r.status != http.StatusNotFound {
		t.Fatalf("missing file = %d", r.status)
	}
	if r := f.do("GET", "/api/v1/nope", "", nil); r.status != http.StatusNotFound || r.errCode() != "not_found" {
		t.Fatalf("unknown API = %d %s", r.status, r.raw)
	}
}
