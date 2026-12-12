package config

import (
	"strings"
	"testing"
	"time"
)

func env(m map[string]string) func(string) string {
	return func(k string) string { return m[k] }
}

func TestDefaultsAreSafe(t *testing.T) {
	c, err := Load(env(nil))
	if err != nil {
		t.Fatal(err)
	}
	if c.Addr != "127.0.0.1:8080" || c.PairingTTL != 120*time.Second || c.Turn.Provider != "" || len(c.AllowedOrigins) != 0 || c.EnrollToken != "" {
		t.Fatalf("defaults = %+v", c)
	}
}

func TestLoadParsesSettings(t *testing.T) {
	c, err := Load(env(map[string]string{
		"NW_HTTP_ADDR":           "127.0.0.1:0",
		"NW_PAIRING_TTL_SECONDS": "60",
		"NW_ALLOWED_ORIGINS":     "https://Nook.Example, http://localhost:5173",
		"NW_PUBLIC_URL":          "https://nook.example/",
		"NW_TURN_PROVIDER":       "coturn-hmac",
		"NW_COTURN_URLS":         "turn:turn.example.com:3478, turns:turn.example.com:5349",
		"NW_ENROLL_TOKEN":        strings.Repeat("e", 24),
	}))
	if err != nil {
		t.Fatal(err)
	}
	if c.PairingTTL != time.Minute || c.PublicURL != "https://nook.example" || len(c.Turn.CoturnURLs) != 2 {
		t.Fatalf("parsed = %+v", c)
	}
	if c.AllowedOrigins[0] != "https://nook.example" || c.AllowedOrigins[1] != "http://localhost:5173" {
		t.Fatalf("origins = %q", c.AllowedOrigins)
	}
}

func TestLoadRejectsUnsafeSettings(t *testing.T) {
	for name, m := range map[string]map[string]string{
		"ttl too short":        {"NW_PAIRING_TTL_SECONDS": "5"},
		"ttl too long":         {"NW_PAIRING_TTL_SECONDS": "3600"},
		"ttl not a number":     {"NW_PAIRING_TTL_SECONDS": "dua"},
		"http public origin":   {"NW_ALLOWED_ORIGINS": "http://nook.example"},
		"wildcard origin":      {"NW_ALLOWED_ORIGINS": "https://*.example"},
		"origin with path":     {"NW_ALLOWED_ORIGINS": "https://nook.example/app"},
		"ws origin":            {"NW_ALLOWED_ORIGINS": "ws://localhost:5173"},
		"short enroll token":   {"NW_ENROLL_TOKEN": "short"},
		"bad addr":             {"NW_HTTP_ADDR": "8080"},
		"header with colon":    {"NW_CLIENT_IP_HEADER": "X-Real-IP: 1"},
		"xff header refused":   {"NW_CLIENT_IP_HEADER": "X-Forwarded-For"},
		"xff lowercase":        {"NW_CLIENT_IP_HEADER": "x-forwarded-for"},
		"forwarded refused":    {"NW_CLIENT_IP_HEADER": "Forwarded"},
		"public url http":      {"NW_PUBLIC_URL": "http://nook.example"},
		"turn ttl out of band": {"NW_TURN_TTL_SECONDS": "10"},
	} {
		if _, err := Load(env(m)); err == nil {
			t.Errorf("%s: Load accepted %v", name, m)
		}
	}
}

func TestOrigin(t *testing.T) {
	for in, want := range map[string]string{
		"https://nook.example":     "https://nook.example",
		"HTTPS://NOOK.example:443": "https://nook.example:443",
		"http://127.0.0.1:8080":    "http://127.0.0.1:8080",
		"http://[::1]:5173":        "http://[::1]:5173",
	} {
		if got, err := Origin(in); err != nil || got != want {
			t.Errorf("Origin(%q) = %q, %v; want %q", in, got, err, want)
		}
	}
	for _, bad := range []string{"", "nook.example", "https://user@nook.example", "https://nook.example?x=1", "javascript:alert(1)", "http://192.0.2.1"} {
		if _, err := Origin(bad); err == nil {
			t.Errorf("Origin(%q) accepted", bad)
		}
	}
}
