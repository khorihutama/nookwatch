// Package api serves the REST endpoints, the WebSocket route and, for
// self-hosting, the static PWA build.
package api

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"

	"github.com/khorihutama/nookwatch/server/internal/config"
	"github.com/khorihutama/nookwatch/server/internal/ratelimit"
	"github.com/khorihutama/nookwatch/server/internal/signal"
	"github.com/khorihutama/nookwatch/server/internal/store"
	"github.com/khorihutama/nookwatch/server/internal/token"
	"github.com/khorihutama/nookwatch/server/internal/turn"
)

// Limits are the rate limits of the API. Tests shrink them.
type Limits struct {
	Register         *ratelimit.Window // camera registrations per IP
	RedeemRequests   *ratelimit.Window // redeem calls per IP
	RedeemFailures   *ratelimit.Window // failed redeems per IP
	RedeemGlobalFail *ratelimit.Window // failed redeems across all IPs
	Pairings         *ratelimit.Window // pairings opened per camera
	Calls            *ratelimit.Window // authenticated calls per device
	ICE              *ratelimit.Window // ICE credential issues per device
	AuthFailures     *ratelimit.Window // bad tokens per IP (REST and WebSocket)
	Handshakes       *ratelimit.Window // WebSocket upgrades per IP
}

// DefaultLimits returns production limits.
func DefaultLimits() Limits {
	return Limits{
		Register:         ratelimit.New(5, time.Hour, nil),
		RedeemRequests:   ratelimit.New(20, time.Minute, nil),
		RedeemFailures:   ratelimit.New(5, 5*time.Minute, nil),
		RedeemGlobalFail: ratelimit.New(100, 5*time.Minute, nil),
		Pairings:         ratelimit.New(10, time.Minute, nil),
		Calls:            ratelimit.New(120, time.Minute, nil),
		ICE:              ratelimit.New(20, time.Minute, nil),
		AuthFailures:     ratelimit.New(10, 5*time.Minute, nil),
		Handshakes:       ratelimit.New(30, time.Minute, nil),
	}
}

// Server holds the API dependencies.
type Server struct {
	cfg    config.Config
	store  *store.Store
	hub    *signal.Hub
	turn   turn.Provider
	log    *slog.Logger
	limits Limits
}

// New returns a Server.
func New(cfg config.Config, st *store.Store, hub *signal.Hub, prov turn.Provider, limits Limits, log *slog.Logger) *Server {
	if log == nil {
		log = slog.New(slog.DiscardHandler)
	}
	return &Server{cfg: cfg, store: st, hub: hub, turn: prov, log: log, limits: limits}
}

// Handler returns the full HTTP handler.
func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", s.healthz)
	mux.HandleFunc("POST /api/v1/cameras", s.registerCamera)
	mux.HandleFunc("POST /api/v1/pairings", s.authed(s.createPairing))
	mux.HandleFunc("POST /api/v1/pairings/redeem", s.redeem)
	mux.HandleFunc("GET /api/v1/me", s.authed(s.me))
	mux.HandleFunc("GET /api/v1/devices", s.authed(s.devices))
	mux.HandleFunc("DELETE /api/v1/devices/{id}", s.authed(s.revokeDevice))
	mux.HandleFunc("POST /api/v1/devices/revoke-all", s.authed(s.revokeAll))
	mux.HandleFunc("GET /api/v1/audit", s.authed(s.audit))
	mux.HandleFunc("GET /api/v1/ice-config", s.authed(s.iceConfig))
	mux.Handle("GET /api/v1/ws", s.hub.Handler(signal.Options{
		ClientIP:      s.clientIP,
		OriginAllowed: s.originAllowed,
		Handshakes:    s.limits.Handshakes,
		AuthFailures:  s.limits.AuthFailures,
	}))
	mux.HandleFunc("/api/", func(w http.ResponseWriter, r *http.Request) {
		writeError(w, http.StatusNotFound, "not_found", "no such endpoint")
	})
	if s.cfg.StaticDir != "" {
		mux.Handle("/", staticHandler(s.cfg.StaticDir))
	}
	return securityHeaders(s.cors(logRequests(s.log, mux)))
}

func (s *Server) healthz(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, map[string]string{"status": "ok", "service": "nookwatch"})
}

func (s *Server) audit1(r *http.Request, dev store.Device, name, detail string) {
	e := store.Event{RoomID: dev.RoomID, DeviceID: dev.ID, Event: name, Detail: detail, IP: s.clientIP(r), UserAgent: r.UserAgent()}
	if err := s.store.Append(r.Context(), e); err != nil {
		s.log.Error("audit append failed", "event", name, "err", err)
	}
}

func tooMany(w http.ResponseWriter, wait time.Duration) {
	w.Header().Set("Retry-After", strconv.Itoa(int(wait.Seconds())))
	writeError(w, http.StatusTooManyRequests, "rate_limited", "too many attempts, try again later")
}

type authedHandler func(w http.ResponseWriter, r *http.Request, dev store.Device)

// authed resolves the bearer token and applies the per-device call budget.
func (s *Server) authed(next authedHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		ip := s.clientIP(r)
		if s.limits.AuthFailures.Blocked(ip) {
			tooMany(w, s.limits.AuthFailures.RetryAfter(ip))
			return
		}
		tok, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
		dev, err := store.Device{}, store.ErrUnauthorized
		if ok {
			dev, err = s.store.Authenticate(r.Context(), strings.TrimSpace(tok))
		}
		if err != nil {
			s.limits.AuthFailures.Fail(ip)
			detail := "token tidak sah"
			code := "unauthorized"
			if errors.Is(err, store.ErrRevoked) {
				detail, code = "token dicabut", "session_revoked"
			}
			s.audit1(r, store.Device{}, store.EvAuthFailed, detail)
			writeError(w, http.StatusUnauthorized, code, "valid device token required")
			return
		}
		if !s.limits.Calls.Allow(dev.ID) {
			tooMany(w, s.limits.Calls.RetryAfter(dev.ID))
			return
		}
		next(w, r, dev)
	}
}

type deviceJSON struct {
	ID         string     `json:"id"`
	Role       store.Role `json:"role"`
	Name       string     `json:"name"`
	CreatedAt  time.Time  `json:"created_at"`
	LastSeenAt *time.Time `json:"last_seen_at,omitempty"`
	RevokedAt  *time.Time `json:"revoked_at,omitempty"`
	Online     bool       `json:"online"`
	Watching   bool       `json:"watching"`
	You        bool       `json:"you"`
}

func optTime(t time.Time) *time.Time {
	if t.IsZero() {
		return nil
	}
	return &t
}

// ---------- cameras and pairing ----------

func (s *Server) registerCamera(w http.ResponseWriter, r *http.Request) {
	ip := s.clientIP(r)
	if s.limits.AuthFailures.Blocked(ip) {
		tooMany(w, s.limits.AuthFailures.RetryAfter(ip))
		return
	}
	if want := s.cfg.EnrollToken; want != "" {
		got := r.Header.Get("X-Nookwatch-Enroll")
		if !token.Equal(token.Hash(got), token.Hash(want)) {
			s.limits.AuthFailures.Fail(ip)
			writeError(w, http.StatusUnauthorized, "enroll_token_required", "camera registration needs the enrollment token")
			return
		}
	}
	if !s.limits.Register.Allow(ip) {
		tooMany(w, s.limits.Register.RetryAfter(ip))
		return
	}
	var req struct {
		RoomName   string `json:"room_name"`
		DeviceName string `json:"device_name"`
	}
	if !decode(w, r, &req) {
		return
	}
	dev, tok, err := s.store.CreateCamera(r.Context(), req.RoomName, req.DeviceName)
	if errors.Is(err, store.ErrBadName) {
		writeError(w, http.StatusBadRequest, "bad_name", err.Error())
		return
	}
	if err != nil {
		s.internal(w, "create camera", err)
		return
	}
	s.audit1(r, dev, store.EvCameraRegistered, dev.Name)
	writeJSON(w, http.StatusCreated, map[string]string{"device_id": dev.ID, "room_id": dev.RoomID, "token": tok})
}

func (s *Server) createPairing(w http.ResponseWriter, r *http.Request, dev store.Device) {
	if dev.Role != store.RoleCamera {
		writeError(w, http.StatusForbidden, "forbidden", "only the camera may open a pairing")
		return
	}
	if !s.limits.Pairings.Allow(dev.ID) {
		tooMany(w, s.limits.Pairings.RetryAfter(dev.ID))
		return
	}
	p, err := s.store.CreatePairing(r.Context(), dev, s.cfg.PairingTTL)
	if err != nil {
		s.internal(w, "create pairing", err)
		return
	}
	ttl := int(s.cfg.PairingTTL.Seconds())
	s.audit1(r, dev, store.EvPairingOpened, fmt.Sprintf("berlaku %d dtk", ttl))
	q := url.Values{"v": {"1"}, "id": {p.ID}, "k": {p.Secret}}
	if s.cfg.PublicURL != "" {
		q.Set("s", s.cfg.PublicURL)
	}
	writeJSON(w, http.StatusCreated, map[string]any{
		"pairing_id":  p.ID,
		"code":        p.Code,
		"secret":      p.Secret,
		"expires_at":  p.ExpiresAt,
		"ttl_seconds": ttl,
		"qr_uri":      "nookwatch://pair?" + q.Encode(),
	})
}

func (s *Server) redeem(w http.ResponseWriter, r *http.Request) {
	ip := s.clientIP(r)
	if s.limits.RedeemGlobalFail.Blocked("") {
		tooMany(w, s.limits.RedeemGlobalFail.RetryAfter(""))
		return
	}
	if s.limits.RedeemFailures.Blocked(ip) {
		tooMany(w, s.limits.RedeemFailures.RetryAfter(ip))
		return
	}
	if !s.limits.RedeemRequests.Allow(ip) {
		tooMany(w, s.limits.RedeemRequests.RetryAfter(ip))
		return
	}
	var req struct {
		Code       string `json:"code"`
		PairingID  string `json:"pairing_id"`
		Secret     string `json:"secret"`
		DeviceName string `json:"device_name"`
	}
	if !decode(w, r, &req) {
		return
	}
	viaCode := req.Code != ""
	if viaCode == (req.PairingID != "" || req.Secret != "") || (!viaCode && (req.PairingID == "" || req.Secret == "")) {
		writeError(w, http.StatusBadRequest, "bad_request", "send either code, or pairing_id with secret")
		return
	}
	var res store.Redeemed
	var err error
	if viaCode {
		res, err = s.store.RedeemCode(r.Context(), req.Code, req.DeviceName)
	} else {
		res, err = s.store.RedeemSecret(r.Context(), req.PairingID, req.Secret, req.DeviceName)
	}
	var status int
	var code, detail string
	switch {
	case err == nil:
		s.audit1(r, res.Device, store.EvPairCreated, res.Device.Name)
		writeJSON(w, http.StatusCreated, map[string]string{
			"device_id": res.Device.ID, "room_id": res.Room.ID, "room_name": res.Room.Name, "role": string(res.Device.Role), "token": res.Token,
		})
		return
	case errors.Is(err, store.ErrBadName):
		writeError(w, http.StatusBadRequest, "bad_name", err.Error())
		return
	case errors.Is(err, store.ErrPairingExpired):
		status, code, detail = http.StatusGone, "pairing_expired", "kode kedaluwarsa"
	case errors.Is(err, store.ErrPairingUsed):
		status, code, detail = http.StatusGone, "pairing_used", "kode sudah dipakai"
	case errors.Is(err, store.ErrPairingInvalid):
		status, code, detail = http.StatusBadRequest, "pairing_invalid", "kode salah"
	default:
		s.internal(w, "redeem", err)
		return
	}
	s.limits.RedeemFailures.Fail(ip)
	s.limits.RedeemGlobalFail.Fail("")
	s.audit1(r, store.Device{RoomID: res.Room.ID}, store.EvPairFailed, detail)
	writeError(w, status, code, err.Error())
}

// ---------- devices, sessions and audit ----------

func (s *Server) me(w http.ResponseWriter, r *http.Request, dev store.Device) {
	room, err := s.store.Room(r.Context(), dev.RoomID)
	if err != nil {
		s.internal(w, "room", err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"device": map[string]any{"id": dev.ID, "role": dev.Role, "name": dev.Name},
		"room":   map[string]string{"id": room.ID, "name": room.Name},
	})
}

func (s *Server) devices(w http.ResponseWriter, r *http.Request, dev store.Device) {
	devs, err := s.store.Devices(r.Context(), dev.RoomID)
	if err != nil {
		s.internal(w, "devices", err)
		return
	}
	online, watching := s.hub.Presence(dev.RoomID)
	out := make([]deviceJSON, 0, len(devs))
	for _, d := range devs {
		out = append(out, deviceJSON{
			ID: d.ID, Role: d.Role, Name: d.Name, CreatedAt: d.CreatedAt,
			LastSeenAt: optTime(d.LastSeenAt), RevokedAt: optTime(d.RevokedAt),
			Online: online[d.ID], Watching: watching[d.ID], You: d.ID == dev.ID,
		})
	}
	writeJSON(w, http.StatusOK, map[string]any{"devices": out, "limit": signal.MaxViewers})
}

func (s *Server) revokeDevice(w http.ResponseWriter, r *http.Request, dev store.Device) {
	changed, err := s.hub.RevokeOne(r.Context(), dev, r.PathValue("id"), s.clientIP(r), r.UserAgent())
	switch {
	case errors.Is(err, store.ErrNotFound):
		writeError(w, http.StatusNotFound, "not_found", "no such device in this room")
	case errors.Is(err, signal.ErrForbidden):
		writeError(w, http.StatusForbidden, "forbidden", "the camera cannot be revoked")
	case err != nil:
		s.internal(w, "revoke", err)
	default:
		writeJSON(w, http.StatusOK, map[string]int{"revoked": len(changed)})
	}
}

func (s *Server) revokeAll(w http.ResponseWriter, r *http.Request, dev store.Device) {
	changed, err := s.hub.RevokeAll(r.Context(), dev, s.clientIP(r), r.UserAgent())
	if err != nil {
		s.internal(w, "revoke all", err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]int{"revoked": len(changed)})
}

func (s *Server) audit(w http.ResponseWriter, r *http.Request, dev store.Device) {
	limit, _ := strconv.Atoi(r.URL.Query().Get("limit"))
	evs, err := s.store.Audit(r.Context(), dev.RoomID, limit)
	if err != nil {
		s.internal(w, "audit", err)
		return
	}
	if evs == nil {
		evs = []store.Event{}
	}
	writeJSON(w, http.StatusOK, map[string]any{"events": evs})
}

// iceConfig returns the ICE servers chosen by the server's provider. It
// takes no input: client-side BYO-TURN settings are never sent here.
func (s *Server) iceConfig(w http.ResponseWriter, r *http.Request, dev store.Device) {
	if !s.limits.ICE.Allow(dev.ID) {
		tooMany(w, s.limits.ICE.RetryAfter(dev.ID))
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 6*time.Second)
	defer cancel()
	servers, err := s.turn.ICEServers(ctx, dev.ID)
	if err != nil {
		s.log.Warn("ice provider failed", "provider", s.turn.Name(), "err", err)
		writeError(w, http.StatusBadGateway, "ice_unavailable", "the TURN provider did not answer")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"ice_servers": servers,
		"provider":    s.turn.Name(),
		"ttl_seconds": int(s.turn.TTL().Seconds()),
	})
}

func (s *Server) internal(w http.ResponseWriter, op string, err error) {
	s.log.Error("internal error", "op", op, "err", err)
	writeError(w, http.StatusInternalServerError, "internal", "internal error")
}
