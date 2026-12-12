package signal

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/khorihutama/nookwatch/server/internal/ratelimit"
	"github.com/khorihutama/nookwatch/server/internal/store"
)

type env struct {
	t     *testing.T
	st    *store.Store
	dir   string
	hub   *Hub
	srv   *httptest.Server
	cam   store.Device
	camTk string
}

func newEnv(t *testing.T, opts Options) *env {
	t.Helper()
	dir := t.TempDir()
	st, err := store.Open(filepath.Join(dir, "nw.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { st.Close() })
	hub := NewHub(st, nil)
	if opts.OriginAllowed == nil {
		opts.OriginAllowed = func(o string, _ *http.Request) bool { return o == "https://nook.example" }
	}
	srv := httptest.NewServer(hub.Handler(opts))
	t.Cleanup(srv.Close)
	cam, tok, err := st.CreateCamera(context.Background(), "Kamar bayi", "HP lama")
	if err != nil {
		t.Fatal(err)
	}
	return &env{t: t, st: st, dir: dir, hub: hub, srv: srv, cam: cam, camTk: tok}
}

// viewer pairs a new viewer into the camera's room and returns its token.
func (e *env) viewer(cam store.Device, name string) (store.Device, string) {
	e.t.Helper()
	p, err := e.st.CreatePairing(context.Background(), cam, time.Minute)
	if err != nil {
		e.t.Fatal(err)
	}
	r, err := e.st.RedeemCode(context.Background(), p.Code, name)
	if err != nil {
		e.t.Fatal(err)
	}
	return r.Device, r.Token
}

type client struct {
	t      *testing.T
	conn   *websocket.Conn
	msgs   chan Outbound
	states chan State
	done   chan struct{}
	err    error
}

func (e *env) dial(hdr http.Header) (*client, *http.Response, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	conn, resp, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(e.srv.URL, "http"), &websocket.DialOptions{HTTPHeader: hdr})
	if err != nil {
		return nil, resp, err
	}
	c := &client{t: e.t, conn: conn, msgs: make(chan Outbound, 64), states: make(chan State, 64), done: make(chan struct{})}
	go c.readAll()
	e.t.Cleanup(func() { conn.CloseNow() })
	return c, resp, nil
}

// readAll reads in the background. A read with an expiring context would
// close the connection, so tests wait on the channel instead.
func (c *client) readAll() {
	defer close(c.done)
	for {
		_, data, err := c.conn.Read(context.Background())
		if err != nil {
			c.err = err
			return
		}
		var m Outbound
		if json.Unmarshal(data, &m) == nil {
			if m.Type == TypeState && m.State != nil {
				select {
				case c.states <- *m.State:
				default:
				}
			} else if m.Type != TypeState {
				c.msgs <- m
			}
		}
	}
}

func (c *client) waitState(pred func(State) bool) State {
	c.t.Helper()
	deadline := time.After(3 * time.Second)
	for {
		select {
		case st := <-c.states:
			if pred(st) {
				return st
			}
		case <-deadline:
			c.t.Fatal("timed out waiting for matching room state")
		}
	}
}

// connect dials and authenticates, failing the test if auth_ok does not come.
func (e *env) connect(tok string) *client {
	e.t.Helper()
	c, _, err := e.dial(nil)
	if err != nil {
		e.t.Fatal(err)
	}
	c.send(map[string]any{"type": "auth", "token": tok})
	c.expect(TypeAuthOK)
	return c
}

func (c *client) send(v any) {
	c.t.Helper()
	data, _ := json.Marshal(v)
	c.sendRaw(data)
}

func (c *client) sendRaw(data []byte) {
	c.t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	if err := c.conn.Write(ctx, websocket.MessageText, data); err != nil {
		c.t.Fatalf("write: %v", err)
	}
}

var errQuiet = errors.New("no message")

// next returns the next message other than "state", or the read error once
// the connection ended, or errQuiet after wait.
func (c *client) next(wait time.Duration) (Outbound, error) {
	select {
	case m := <-c.msgs:
		return m, nil
	case <-time.After(wait):
		return Outbound{}, errQuiet
	case <-c.done:
		select {
		case m := <-c.msgs:
			return m, nil
		default:
			return Outbound{}, c.err
		}
	}
}

func (c *client) expect(typ string) Outbound {
	c.t.Helper()
	m, err := c.next(3 * time.Second)
	if err != nil {
		c.t.Fatalf("waiting for %s: %v", typ, err)
	}
	if m.Type != typ {
		c.t.Fatalf("got %+v, want type %s", m, typ)
	}
	return m
}

func (c *client) expectError(code string) Outbound {
	c.t.Helper()
	m := c.expect(TypeError)
	if m.Code != code {
		c.t.Fatalf("error code %q (%s), want %q", m.Code, m.Message, code)
	}
	return m
}

func (c *client) expectQuiet() {
	c.t.Helper()
	if m, err := c.next(200 * time.Millisecond); err == nil {
		c.t.Fatalf("expected no message, got %+v", m)
	}
}

// expectClosed reads until the connection ends and checks the close code.
func (c *client) expectClosed(code websocket.StatusCode) {
	c.t.Helper()
	for {
		_, err := c.next(3 * time.Second)
		if err == nil {
			continue
		}
		if err == errQuiet {
			c.t.Fatalf("connection still open, want close %d", code)
		}
		if got := websocket.CloseStatus(err); got != code {
			c.t.Fatalf("close status %d (%v), want %d", got, err, code)
		}
		return
	}
}

func (e *env) events(roomID string) []string {
	e.t.Helper()
	// Audit rows are written right after the hub releases its lock.
	time.Sleep(50 * time.Millisecond)
	evs, err := e.st.Audit(context.Background(), roomID, 200)
	if err != nil {
		e.t.Fatal(err)
	}
	var out []string
	for _, ev := range evs {
		out = append(out, ev.Event)
	}
	return out
}

func has(list []string, s string) bool {
	for _, v := range list {
		if v == s {
			return true
		}
	}
	return false
}

const sdp = "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\ns=-\r\n"

func TestFirstMessageMustAuthenticate(t *testing.T) {
	e := newEnv(t, Options{})
	c, _, err := e.dial(nil)
	if err != nil {
		t.Fatal(err)
	}
	c.send(map[string]any{"type": "watch_start"})
	c.expectClosed(CloseProtocol)
	if evs := e.events(""); !has(evs, store.EvAuthFailed) {
		t.Fatalf("auth failure not audited: %v", evs)
	}
}

func TestBadTokensAreRejectedThenTheIPIsBlocked(t *testing.T) {
	e := newEnv(t, Options{AuthFailures: ratelimit.New(3, time.Minute, nil)})
	for range 3 {
		c, _, err := e.dial(nil)
		if err != nil {
			t.Fatal(err)
		}
		c.send(map[string]any{"type": "auth", "token": "nw1.dev_nope.secret"})
		c.expectClosed(CloseUnauthorized)
	}
	_, resp, err := e.dial(nil)
	if err == nil || resp == nil || resp.StatusCode != http.StatusTooManyRequests {
		t.Fatalf("fourth handshake: err=%v resp=%v, want 429", err, resp)
	}
}

func TestHandshakeRateLimit(t *testing.T) {
	e := newEnv(t, Options{Handshakes: ratelimit.New(2, time.Minute, nil)})
	for range 2 {
		if _, _, err := e.dial(nil); err != nil {
			t.Fatal(err)
		}
	}
	if _, resp, err := e.dial(nil); err == nil || resp.StatusCode != http.StatusTooManyRequests {
		t.Fatalf("third handshake should be rate limited, err=%v", err)
	}
}

func TestForeignOriginIsRefused(t *testing.T) {
	e := newEnv(t, Options{})
	_, resp, err := e.dial(http.Header{"Origin": {"https://evil.example"}})
	if err == nil || resp == nil || resp.StatusCode != http.StatusForbidden {
		t.Fatalf("foreign origin: err=%v, want 403", err)
	}
	if _, _, err := e.dial(http.Header{"Origin": {"https://nook.example"}}); err != nil {
		t.Fatalf("allowed origin refused: %v", err)
	}
}

func TestRolesAreEnforcedPerMessage(t *testing.T) {
	e := newEnv(t, Options{})
	_, vTok := e.viewer(e.cam, "Viewer")
	cam := e.connect(e.camTk)
	v := e.connect(vTok)

	v.send(map[string]any{"type": "offer", "to": e.cam.ID, "sdp": sdp})
	v.expectError(CodeForbidden)
	cam.send(map[string]any{"type": "watch_start"})
	cam.expectError(CodeForbidden)
	cam.send(map[string]any{"type": "answer", "sdp": sdp})
	cam.expectError(CodeForbidden)
	for _, serverOnly := range []string{TypeStreamStart, TypeStreamStop, TypeSessionRevoked, TypeAuthOK, TypeState, TypeAuth} {
		v.send(map[string]any{"type": serverOnly})
		v.expectError(CodeForbidden)
	}
	// A viewer must be watching before it may answer.
	v.send(map[string]any{"type": "answer", "sdp": sdp})
	v.expectError(CodeNotWatching)
	cam.expectQuiet()

	if evs := e.events(e.cam.RoomID); !has(evs, store.EvMessageRejected) {
		t.Fatalf("rejected messages not audited: %v", evs)
	}
}

func TestWatchFlowRelaysSignalingAndStopsCamera(t *testing.T) {
	e := newEnv(t, Options{})
	v1, v1Tok := e.viewer(e.cam, "iPhone")
	cam := e.connect(e.camTk)
	v := e.connect(v1Tok)

	v.send(map[string]any{"type": "watch_start"})
	start := cam.expect(TypeStreamStart)
	if start.ViewerID != v1.ID || !start.First || start.ViewerName != "iPhone" {
		t.Fatalf("stream_start = %+v", start)
	}

	cam.send(map[string]any{"type": "offer", "to": v1.ID, "sdp": sdp})
	if m := v.expect(TypeOffer); m.From != e.cam.ID || m.SDP != sdp {
		t.Fatalf("offer = %+v", m)
	}
	v.send(map[string]any{"type": "answer", "sdp": sdp})
	if m := cam.expect(TypeAnswer); m.From != v1.ID {
		t.Fatalf("answer = %+v", m)
	}
	cand := map[string]any{"candidate": "candidate:1 1 udp 2122260223 192.0.2.5 50000 typ host", "sdpMid": "0", "sdpMLineIndex": 0}
	cam.send(map[string]any{"type": "ice_candidate", "to": v1.ID, "candidate": cand})
	if m := v.expect(TypeICE); m.Candidate == nil || m.From != e.cam.ID {
		t.Fatalf("camera ice = %+v", m)
	}
	v.send(map[string]any{"type": "ice_candidate", "candidate": cand})
	if m := cam.expect(TypeICE); m.From != v1.ID {
		t.Fatalf("viewer ice = %+v", m)
	}

	v.send(map[string]any{"type": "watch_stop"})
	stop := cam.expect(TypeStreamStop)
	if stop.ViewerID != v1.ID || !stop.Last {
		t.Fatalf("stream_stop = %+v, want last=true", stop)
	}
	evs := e.events(e.cam.RoomID)
	for _, want := range []string{store.EvViewerConnected, store.EvStreamStarted, store.EvStreamStopped, store.EvWatchStarted, store.EvWatchStopped} {
		if !has(evs, want) {
			t.Errorf("audit missing %s: %v", want, evs)
		}
	}
}

func TestThirdViewerIsRefused(t *testing.T) {
	e := newEnv(t, Options{})
	cam := e.connect(e.camTk)
	var viewers []*client
	for _, name := range []string{"Satu", "Dua", "Tiga"} {
		_, tok := e.viewer(e.cam, name)
		viewers = append(viewers, e.connect(tok))
	}
	viewers[0].send(map[string]any{"type": "watch_start"})
	cam.expect(TypeStreamStart)
	viewers[1].send(map[string]any{"type": "watch_start"})
	if m := cam.expect(TypeStreamStart); m.First {
		t.Fatal("second viewer must not be marked first")
	}
	viewers[2].send(map[string]any{"type": "watch_start"})
	viewers[2].expectError(CodeViewerLimit)
	cam.expectQuiet()
	if evs := e.events(e.cam.RoomID); !has(evs, store.EvViewerLimit) {
		t.Fatalf("limit not audited: %v", evs)
	}

	// When one leaves, the third may join.
	viewers[0].send(map[string]any{"type": "watch_stop"})
	if m := cam.expect(TypeStreamStop); m.Last {
		t.Fatal("one viewer still watches, last must be false")
	}
	viewers[2].send(map[string]any{"type": "watch_start"})
	cam.expect(TypeStreamStart)
}

func TestNoCrossRoomSignaling(t *testing.T) {
	e := newEnv(t, Options{})
	camB, camBTk, err := e.st.CreateCamera(context.Background(), "Ruang lain", "HP B")
	if err != nil {
		t.Fatal(err)
	}
	vB, vBTok := e.viewer(camB, "Viewer B")
	_, vATok := e.viewer(e.cam, "Viewer A")

	camA := e.connect(e.camTk)
	camBc := e.connect(camBTk)
	viewerB := e.connect(vBTok)
	viewerA := e.connect(vATok)

	viewerB.send(map[string]any{"type": "watch_start"})
	camBc.expect(TypeStreamStart)

	// Camera A addresses viewer B, which watches in room B.
	camA.send(map[string]any{"type": "offer", "to": vB.ID, "sdp": sdp})
	camA.expectError(CodeUnknownPeer)
	viewerB.expectQuiet()

	// Viewer A names camera B as the target.
	viewerA.send(map[string]any{"type": "watch_start"})
	camA.expect(TypeStreamStart)
	viewerA.send(map[string]any{"type": "answer", "to": camB.ID, "sdp": sdp})
	viewerA.expectError(CodeForbidden)
	camBc.expectQuiet()

	// Revoking a device of another room reports not found and changes nothing.
	camA.send(map[string]any{"type": "revoke", "device_id": vB.ID})
	camA.expectError(CodeNotFound)
	viewerB.send(map[string]any{"type": "ping"})
	viewerB.expect(TypePong)
}

func TestOfferToIdleViewerIsRefused(t *testing.T) {
	e := newEnv(t, Options{})
	v, vTok := e.viewer(e.cam, "Diam")
	cam := e.connect(e.camTk)
	idle := e.connect(vTok)
	cam.send(map[string]any{"type": "offer", "to": v.ID, "sdp": sdp})
	cam.expectError(CodeNotWatching)
	idle.expectQuiet()
}

func TestRevokeCutsTheSessionAndStopsTheCamera(t *testing.T) {
	e := newEnv(t, Options{})
	v1, v1Tok := e.viewer(e.cam, "Satu")
	v2, v2Tok := e.viewer(e.cam, "Dua")
	cam := e.connect(e.camTk)
	c1 := e.connect(v1Tok)
	c2 := e.connect(v2Tok)
	c1.send(map[string]any{"type": "watch_start"})
	cam.expect(TypeStreamStart)
	c2.send(map[string]any{"type": "watch_start"})
	cam.expect(TypeStreamStart)

	// Viewer 2 revokes viewer 1.
	c2.send(map[string]any{"type": "revoke", "device_id": v1.ID})
	if m := c1.expect(TypeSessionRevoked); m.By != "Dua" {
		t.Fatalf("session_revoked = %+v", m)
	}
	c1.expectClosed(CloseRevoked)
	if m := cam.expect(TypeStreamStop); m.ViewerID != v1.ID || m.Last {
		t.Fatalf("stream_stop for v1 = %+v", m)
	}

	// The revoked token cannot come back.
	again, _, err := e.dial(nil)
	if err != nil {
		t.Fatal(err)
	}
	again.send(map[string]any{"type": "auth", "token": v1Tok})
	again.expectClosed(CloseRevoked)

	// The camera revokes everyone left; the encoder must stop.
	cam.send(map[string]any{"type": "revoke_all"})
	c2.expect(TypeSessionRevoked)
	c2.expectClosed(CloseRevoked)
	if m := cam.expect(TypeStreamStop); m.ViewerID != v2.ID || !m.Last {
		t.Fatalf("final stream_stop = %+v, want last", m)
	}
	if evs := e.events(e.cam.RoomID); !has(evs, store.EvSessionRevoked) || !has(evs, store.EvStreamStopped) {
		t.Fatalf("audit = %v", evs)
	}
}

func TestViewerCannotRevokeTheCamera(t *testing.T) {
	e := newEnv(t, Options{})
	_, vTok := e.viewer(e.cam, "Viewer")
	cam := e.connect(e.camTk)
	v := e.connect(vTok)
	v.send(map[string]any{"type": "revoke", "device_id": e.cam.ID})
	v.expectError(CodeForbidden)
	cam.send(map[string]any{"type": "ping"})
	cam.expect(TypePong)
}

func TestUnknownFieldsAreRefusedAndNeverStored(t *testing.T) {
	e := newEnv(t, Options{})
	_, vTok := e.viewer(e.cam, "Viewer")
	v := e.connect(vTok)
	const canary = "byo-turn-canary-7f3a9c"
	for _, raw := range []string{
		`{"type":"ping","turn_credential":"` + canary + `"}`,
		`{"type":"watch_start","iceServers":[{"urls":"turn:turn.example.com","username":"` + canary + `","credential":"` + canary + `"}]}`,
		`{"type":"ping"} {"type":"ping"}`,
		`not json`,
		`{"type":"ping","token":"` + canary + `"}`,
	} {
		v.sendRaw([]byte(raw))
		v.expectError(CodeBadMessage)
	}
	e.st.Close()
	matches, _ := filepath.Glob(filepath.Join(e.dir, "nw.db*"))
	for _, f := range matches {
		data, err := os.ReadFile(f)
		if err != nil {
			t.Fatal(err)
		}
		if bytes.Contains(data, []byte(canary)) {
			t.Fatalf("canary credential found in %s", filepath.Base(f))
		}
	}
}

func TestMessageFloodIsCut(t *testing.T) {
	e := newEnv(t, Options{MessagesPerWindow: 5, MessageWindow: time.Minute})
	_, vTok := e.viewer(e.cam, "Banjir")
	v := e.connect(vTok)
	for range 5 {
		v.send(map[string]any{"type": "ping"})
		v.expect(TypePong)
	}
	v.send(map[string]any{"type": "ping"})
	v.expectError(CodeRateLimited)
	v.expectClosed(CloseRateLimited)
	if evs := e.events(e.cam.RoomID); !has(evs, store.EvRateLimited) {
		t.Fatalf("flood not audited: %v", evs)
	}
}

func TestCameraLossEndsWatching(t *testing.T) {
	e := newEnv(t, Options{})
	_, vTok := e.viewer(e.cam, "Viewer")
	cam := e.connect(e.camTk)
	v := e.connect(vTok)
	v.send(map[string]any{"type": "watch_start"})
	cam.expect(TypeStreamStart)
	cam.conn.Close(websocket.StatusNormalClosure, "")
	v.expect(TypeCameraOffline)
	v.send(map[string]any{"type": "watch_start"})
	v.expectError(CodeCameraOffline)
	if evs := e.events(e.cam.RoomID); !has(evs, store.EvCameraDisconnected) || !has(evs, store.EvStreamStopped) {
		t.Fatalf("audit = %v", evs)
	}
}

func TestSecondConnectionReplacesTheFirst(t *testing.T) {
	e := newEnv(t, Options{})
	_, vTok := e.viewer(e.cam, "Viewer")
	first := e.connect(vTok)
	second := e.connect(vTok)
	first.expectClosed(CloseReplaced)
	second.send(map[string]any{"type": "ping"})
	second.expect(TypePong)
}

func TestPresence(t *testing.T) {
	e := newEnv(t, Options{})
	v, vTok := e.viewer(e.cam, "Viewer")
	cam := e.connect(e.camTk)
	c := e.connect(vTok)
	c.send(map[string]any{"type": "watch_start"})
	cam.expect(TypeStreamStart)
	online, watching := e.hub.Presence(e.cam.RoomID)
	if !online[e.cam.ID] || !online[v.ID] || !watching[v.ID] || watching[e.cam.ID] {
		t.Fatalf("presence online=%v watching=%v", online, watching)
	}
}

func TestDecodeAndValidate(t *testing.T) {
	bad := []string{
		`{"type":"offer","to":"dev_x","sdp":"not sdp"}`,
		`{"type":"offer","to":"dev_x","sdp":"v=0` + strings.Repeat("a", maxSDP) + `"}`,
		`{"type":"ice_candidate","candidate":{"candidate":"evil"}}`,
		`{"type":"ice_candidate"}`,
		`{"type":"ice_candidate","candidate":{"candidate":"candidate:1","sdpMLineIndex":99}}`,
		`{"type":"revoke"}`,
		`{"type":"watch_start","sdp":"v=0"}`,
		`{"type":"ping","device_id":"dev_x"}`,
	}
	for _, raw := range bad {
		m, err := Decode([]byte(raw))
		if err == nil && validate(m) == nil {
			t.Errorf("accepted %s", raw)
		}
	}
	m, err := Decode([]byte(`{"type":"ice_candidate","to":"dev_x","candidate":{"candidate":"","sdpMid":"0"}}`))
	if err != nil || validate(m) != nil {
		t.Errorf("end-of-candidates refused: %v", err)
	}
}

func TestAuthorizeMatrix(t *testing.T) {
	for _, typ := range []string{TypeOffer, TypeICE, TypePing, TypeRevoke, TypeRevokeAll, TypeCameraFacing} {
		if !Authorize(store.RoleCamera, typ) {
			t.Errorf("camera should send %s", typ)
		}
	}
	for _, typ := range []string{TypeWatchStart, TypeWatchStop, TypeAnswer, TypeAuth, TypeStreamStart, TypeStreamStop, TypeCameraSwitch} {
		if Authorize(store.RoleCamera, typ) {
			t.Errorf("camera must not send %s", typ)
		}
	}
	for _, typ := range []string{TypeWatchStart, TypeWatchStop, TypeAnswer, TypeICE, TypePing, TypeRevoke, TypeRevokeAll, TypeCameraSwitch} {
		if !Authorize(store.RoleViewer, typ) {
			t.Errorf("viewer should send %s", typ)
		}
	}
	for _, typ := range []string{TypeOffer, TypeAuth, TypeStreamStart, TypeStreamStop, TypeSessionRevoked, TypeCameraFacing, "anything"} {
		if Authorize(store.RoleViewer, typ) {
			t.Errorf("viewer must not send %s", typ)
		}
	}
	if Authorize(store.Role("admin"), TypePing) {
		t.Error("unknown role authorized")
	}
}

func TestWSRateLimitDoesNotFloodAuditLog(t *testing.T) {
	e := newEnv(t, Options{Handshakes: ratelimit.New(2, time.Minute, nil)})
	for range 2 {
		if _, _, err := e.dial(nil); err != nil {
			t.Fatal(err)
		}
	}
	for i := range 50 {
		_, resp, err := e.dial(nil)
		if err == nil || resp == nil || resp.StatusCode != http.StatusTooManyRequests {
			t.Fatalf("blocked attempt %d: err=%v resp=%v, want 429", i, err, resp)
		}
		if resp.Header.Get("Retry-After") == "" {
			t.Fatalf("blocked attempt %d missing Retry-After", i)
		}
	}
	count := 0
	for _, ev := range e.events("") {
		if ev == store.EvRateLimited {
			count++
		}
	}
	if count != 1 {
		t.Fatalf("EvRateLimited audit rows = %d, want exactly 1", count)
	}
}

type hookStore struct {
	*store.Store
	afterAuth func(store.Device)
}

func (s *hookStore) Authenticate(ctx context.Context, tok string) (store.Device, error) {
	d, err := s.Store.Authenticate(ctx, tok)
	if err == nil && s.afterAuth != nil {
		s.afterAuth(d)
	}
	return d, err
}

func TestJoinRejectsPeerRevokedAfterAuthenticate(t *testing.T) {
	dir := t.TempDir()
	st, err := store.Open(filepath.Join(dir, "nw.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { st.Close() })
	cam, _, err := st.CreateCamera(context.Background(), "Kamar", "HP")
	if err != nil {
		t.Fatal(err)
	}
	p, err := st.CreatePairing(context.Background(), cam, time.Minute)
	if err != nil {
		t.Fatal(err)
	}
	red, err := st.RedeemCode(context.Background(), p.Code, "Viewer")
	if err != nil {
		t.Fatal(err)
	}

	var hub *Hub
	hs := &hookStore{
		Store: st,
		afterAuth: func(d store.Device) {
			if d.ID == red.Device.ID {
				_, _ = hub.RevokeOne(context.Background(), cam, d.ID, "127.0.0.1", "test")
			}
		},
	}
	hub = NewHub(hs, nil)
	srv := httptest.NewServer(hub.Handler(Options{
		OriginAllowed: func(string, *http.Request) bool { return true },
	}))
	t.Cleanup(srv.Close)

	e := &env{t: t, st: st, dir: dir, hub: hub, srv: srv, cam: cam}
	c, _, err := e.dial(nil)
	if err != nil {
		t.Fatal(err)
	}
	c.send(map[string]any{"type": "auth", "token": red.Token})
	// Must close with 4403 and must never receive auth_ok.
	m, rerr := c.next(3 * time.Second)
	if rerr == nil {
		t.Fatalf("revoked peer received unexpected message %+v instead of close 4403", m)
	}
	if got := websocket.CloseStatus(rerr); got != CloseRevoked {
		t.Fatalf("close status = %d (%v), want %d", got, rerr, CloseRevoked)
	}
	online, _ := hub.Presence(cam.RoomID)
	if online[red.Device.ID] {
		t.Fatal("revoked viewer remained in hub presence")
	}
}

func TestCameraSwitchAndFacingFlow(t *testing.T) {
	e := newEnv(t, Options{})
	vDev, vTok := e.viewer(e.cam, "HP Ibu")
	v := e.connect(vTok)

	// Camera offline -> camera_switch refused with camera_offline.
	v.send(map[string]any{"type": TypeCameraSwitch})
	v.expectError(CodeCameraOffline)

	cam := e.connect(e.camTk)
	v.waitState(func(s State) bool { return s.CameraOnline })

	// Viewer not watching -> camera_switch refused with not_watching.
	v.send(map[string]any{"type": TypeCameraSwitch})
	v.expectError(CodeNotWatching)
	cam.expectQuiet()

	// Camera cannot send camera_switch; viewer cannot send camera_facing.
	cam.send(map[string]any{"type": TypeCameraSwitch})
	cam.expectError(CodeForbidden)
	v.send(map[string]any{"type": TypeCameraFacing, "facing": FacingFront})
	v.expectError(CodeForbidden)

	// Camera reports initial back facing -> broadcast to viewer.
	cam.send(map[string]any{"type": TypeCameraFacing, "facing": FacingBack})
	st := v.waitState(func(s State) bool { return s.CameraFacing == FacingBack })
	if !st.CameraOnline || st.CameraFacing != FacingBack {
		t.Fatalf("state = %+v, want camera_online=true camera_facing=back", st)
	}

	// Invalid camera_facing values are rejected.
	for _, bad := range []map[string]any{
		{"type": TypeCameraFacing},
		{"type": TypeCameraFacing, "facing": "left"},
		{"type": TypeCameraFacing, "facing": "front", "to": vDev.ID},
	} {
		cam.send(bad)
		cam.expectError(CodeBadMessage)
	}

	// Viewer starts watching, then requests camera_switch -> forwarded to camera + audited.
	v.send(map[string]any{"type": TypeWatchStart})
	cam.expect(TypeStreamStart)

	v.send(map[string]any{"type": TypeCameraSwitch})
	sw := cam.expect(TypeCameraSwitch)
	if sw.From != vDev.ID {
		t.Fatalf("camera_switch from = %q, want %q", sw.From, vDev.ID)
	}

	// Camera confirms switch to front -> broadcast to room.
	cam.send(map[string]any{"type": TypeCameraFacing, "facing": FacingFront})
	v.waitState(func(s State) bool { return s.CameraFacing == FacingFront })

	// Newly joining viewer immediately sees current camera_facing.
	_, v2Tok := e.viewer(e.cam, "Tablet")
	v2 := e.connect(v2Tok)
	v2.waitState(func(s State) bool { return s.CameraOnline && s.CameraFacing == FacingFront })

	// Camera disconnects -> camera_facing clears on broadcast.
	cam.conn.Close(websocket.StatusNormalClosure, "bye")
	v.waitState(func(s State) bool { return !s.CameraOnline && s.CameraFacing == "" })

	// Audit event recorded.
	found := false
	for _, ev := range e.events(e.cam.RoomID) {
		if ev == store.EvCameraSwitch {
			found = true
			break
		}
	}
	if !found {
		t.Fatalf("missing %q audit event in %v", store.EvCameraSwitch, e.events(e.cam.RoomID))
	}
}
