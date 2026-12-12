package api

import (
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/url"
	"strings"
	"time"

	"github.com/khorihutama/nookwatch/server/internal/config"
	"github.com/khorihutama/nookwatch/server/internal/ratelimit"
)

// csp allows the PWA to reach its own origin and any https/wss signaling
// server chosen by the user. Plain http/ws only for loopback development.
const csp = "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data: blob:; " +
	"media-src 'self' blob:; font-src 'self'; worker-src 'self'; manifest-src 'self'; " +
	"connect-src 'self' https: wss: http://localhost:* http://127.0.0.1:* ws://localhost:* ws://127.0.0.1:*; " +
	"object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'"

func securityHeaders(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		h := w.Header()
		h.Set("Content-Security-Policy", csp)
		h.Set("X-Content-Type-Options", "nosniff")
		h.Set("Referrer-Policy", "no-referrer")
		h.Set("X-Frame-Options", "DENY")
		h.Set("Cross-Origin-Opener-Policy", "same-origin")
		h.Set("Permissions-Policy", "camera=(self), microphone=(), geolocation=(), payment=(), usb=()")
		if r.TLS != nil {
			h.Set("Strict-Transport-Security", "max-age=31536000")
		}
		next.ServeHTTP(w, r)
	})
}

// originAllowed accepts only validated origins (https, or http for loopback).
// When NW_PUBLIC_URL is set, same-host matching is checked against it directly
// (loopback same-host remains allowed for local development); otherwise
// same-host requests must still satisfy the scheme rules enforced by config.Origin.
func (s *Server) originAllowed(origin string, r *http.Request) bool {
	o, err := config.Origin(origin)
	if err != nil {
		return false
	}
	if s.cfg.PublicURL != "" && o == s.cfg.PublicURL {
		return true
	}
	for _, a := range s.cfg.AllowedOrigins {
		if o == a {
			return true
		}
	}
	u, err := url.Parse(o)
	if err != nil || u.Host == "" {
		return false
	}
	if strings.EqualFold(u.Host, r.Host) {
		if s.cfg.PublicURL == "" || config.IsLoopback(u.Hostname()) {
			return true
		}
	}
	return false
}

// cors answers preflights and refuses API calls from foreign browser origins.
// /healthz is open to any origin so a viewer can test a self-hosted server.
func (s *Server) cors(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		origin := r.Header.Get("Origin")
		switch {
		case r.URL.Path == "/healthz":
			w.Header().Set("Access-Control-Allow-Origin", "*")
		case origin != "" && strings.HasPrefix(r.URL.Path, "/api/"):
			w.Header().Add("Vary", "Origin")
			if !s.originAllowed(origin, r) {
				writeError(w, http.StatusForbidden, "origin_not_allowed", "this origin may not call the API")
				return
			}
			h := w.Header()
			h.Set("Access-Control-Allow-Origin", origin)
			h.Set("Access-Control-Allow-Headers", "Authorization, Content-Type, X-Nookwatch-Enroll")
			h.Set("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS")
			h.Set("Access-Control-Max-Age", "600")
		}
		if r.Method == http.MethodOptions {
			w.WriteHeader(http.StatusNoContent)
			return
		}
		next.ServeHTTP(w, r)
	})
}

type statusWriter struct {
	http.ResponseWriter
	status int
}

func (w *statusWriter) WriteHeader(code int) {
	w.status = code
	w.ResponseWriter.WriteHeader(code)
}

// Unwrap lets the WebSocket upgrade reach the Hijacker.
func (w *statusWriter) Unwrap() http.ResponseWriter { return w.ResponseWriter }

// logRequests logs method, path and status only. Query strings, headers and
// bodies are never logged, so tokens and codes cannot leak into logs.
func logRequests(log *slog.Logger, next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		start := time.Now()
		sw := &statusWriter{ResponseWriter: w, status: http.StatusOK}
		next.ServeHTTP(sw, r)
		log.Info("http", "method", r.Method, "path", r.URL.Path, "status", sw.status, "ms", time.Since(start).Milliseconds())
	})
}

// clientIP returns the caller address normalised for rate limiting (IPv6 /64
// prefix grouping). When NW_CLIENT_IP_HEADER is configured, only a single,
// comma-free IP header value is accepted; multi-value or comma-separated headers
// fail safe to the TCP peer address.
func (s *Server) clientIP(r *http.Request) string {
	if h := s.cfg.ClientIPHeader; h != "" {
		vals := r.Header.Values(h)
		if len(vals) == 1 {
			v := strings.TrimSpace(vals[0])
			if v != "" && !strings.Contains(v, ",") {
				if ip := net.ParseIP(v); ip != nil {
					return ratelimit.NormalizeIP(ip.String())
				}
			}
		}
	}
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return ratelimit.NormalizeIP(r.RemoteAddr)
	}
	return ratelimit.NormalizeIP(host)
}

type apiError struct {
	Code    string `json:"code"`
	Message string `json:"message"`
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func writeError(w http.ResponseWriter, status int, code, msg string) {
	writeJSON(w, status, map[string]apiError{"error": {Code: code, Message: msg}})
}

// decode reads one small JSON object with known fields only.
func decode(w http.ResponseWriter, r *http.Request, v any) bool {
	if ct := r.Header.Get("Content-Type"); !strings.HasPrefix(ct, "application/json") {
		writeError(w, http.StatusUnsupportedMediaType, "bad_request", "Content-Type must be application/json")
		return false
	}
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4<<10))
	dec.DisallowUnknownFields()
	if err := dec.Decode(v); err != nil {
		writeError(w, http.StatusBadRequest, "bad_request", "body must be a JSON object with known fields")
		return false
	}
	if _, err := dec.Token(); !errors.Is(err, io.EOF) {
		writeError(w, http.StatusBadRequest, "bad_request", "body must hold one JSON object")
		return false
	}
	return true
}
