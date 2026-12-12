// Package config reads the server settings from environment variables.
// Nothing secret has a default: provider keys must come from the environment.
package config

import (
	"errors"
	"fmt"
	"net"
	"net/url"
	"strconv"
	"strings"
	"time"

	"github.com/khorihutama/nookwatch/server/internal/turn"
)

// Config holds every server setting.
type Config struct {
	Addr           string        // NW_HTTP_ADDR
	DBPath         string        // NW_DB_PATH
	StaticDir      string        // NW_STATIC_DIR: serve the PWA build (self-host)
	PublicURL      string        // NW_PUBLIC_URL: put in pairing QR codes
	AllowedOrigins []string      // NW_ALLOWED_ORIGINS: extra browser origins
	ClientIPHeader string        // NW_CLIENT_IP_HEADER: trusted proxy header
	EnrollToken    string        // NW_ENROLL_TOKEN: required to register cameras
	PairingTTL     time.Duration // NW_PAIRING_TTL_SECONDS
	Turn           turn.Config
}

// Load reads the configuration through getenv (os.Getenv in production).
func Load(getenv func(string) string) (Config, error) {
	var errs []error
	c := Config{
		Addr:           or(getenv("NW_HTTP_ADDR"), "127.0.0.1:8080"),
		DBPath:         or(getenv("NW_DB_PATH"), "nookwatch.db"),
		StaticDir:      strings.TrimSpace(getenv("NW_STATIC_DIR")),
		ClientIPHeader: strings.TrimSpace(getenv("NW_CLIENT_IP_HEADER")),
		EnrollToken:    getenv("NW_ENROLL_TOKEN"),
	}
	if _, _, err := net.SplitHostPort(c.Addr); err != nil {
		errs = append(errs, fmt.Errorf("NW_HTTP_ADDR %q: want host:port", c.Addr))
	}
	if c.EnrollToken != "" && len(c.EnrollToken) < 24 {
		errs = append(errs, errors.New("NW_ENROLL_TOKEN must be at least 24 characters"))
	}
	if h := c.ClientIPHeader; h != "" {
		switch {
		case strings.ContainsAny(h, " :\r\n"):
			errs = append(errs, errors.New("NW_CLIENT_IP_HEADER must be a bare header name"))
		case strings.EqualFold(h, "X-Forwarded-For") || strings.EqualFold(h, "Forwarded"):
			errs = append(errs, errors.New("NW_CLIENT_IP_HEADER must be a single-IP header overwritten by the proxy (e.g. CF-Connecting-IP or X-Real-IP), not X-Forwarded-For"))
		}
	}

	if v := strings.TrimSpace(getenv("NW_PUBLIC_URL")); v != "" {
		o, err := Origin(v)
		if err != nil {
			errs = append(errs, fmt.Errorf("NW_PUBLIC_URL: %w", err))
		}
		c.PublicURL = o
	}
	for _, o := range turn.SplitList(getenv("NW_ALLOWED_ORIGINS")) {
		n, err := Origin(o)
		if err != nil {
			errs = append(errs, fmt.Errorf("NW_ALLOWED_ORIGINS: %w", err))
			continue
		}
		c.AllowedOrigins = append(c.AllowedOrigins, n)
	}

	ttl, err := seconds(getenv("NW_PAIRING_TTL_SECONDS"), 120, 30, 600)
	if err != nil {
		errs = append(errs, fmt.Errorf("NW_PAIRING_TTL_SECONDS: %w", err))
	}
	c.PairingTTL = ttl
	turnTTL, err := seconds(getenv("NW_TURN_TTL_SECONDS"), 3600, 60, 86400)
	if err != nil {
		errs = append(errs, fmt.Errorf("NW_TURN_TTL_SECONDS: %w", err))
	}
	c.Turn = turn.Config{
		Provider:           strings.TrimSpace(getenv("NW_TURN_PROVIDER")),
		STUNURLs:           turn.SplitList(getenv("NW_STUN_URLS")),
		TTL:                turnTTL,
		CloudflareKeyID:    strings.TrimSpace(getenv("NW_CF_TURN_KEY_ID")),
		CloudflareKeyToken: getenv("NW_CF_TURN_KEY_TOKEN"),
		MeteredApp:         strings.TrimSpace(getenv("NW_METERED_APP")),
		MeteredAPIKey:      getenv("NW_METERED_API_KEY"),
		CoturnURLs:         turn.SplitList(getenv("NW_COTURN_URLS")),
		CoturnSecret:       getenv("NW_COTURN_SECRET"),
	}
	return c, errors.Join(errs...)
}

func or(v, def string) string {
	if v = strings.TrimSpace(v); v == "" {
		return def
	}
	return v
}

func seconds(v string, def, min, max int) (time.Duration, error) {
	n := def
	if v = strings.TrimSpace(v); v != "" {
		var err error
		if n, err = strconv.Atoi(v); err != nil {
			return time.Duration(def) * time.Second, errors.New("not a number")
		}
	}
	if n < min || n > max {
		return time.Duration(def) * time.Second, fmt.Errorf("must be %d to %d", min, max)
	}
	return time.Duration(n) * time.Second, nil
}

// IsLoopback reports whether host (without port) is localhost or a loopback IP.
func IsLoopback(host string) bool {
	if strings.EqualFold(host, "localhost") {
		return true
	}
	ip := net.ParseIP(strings.Trim(host, "[]"))
	return ip != nil && ip.IsLoopback()
}

// Origin normalises a browser origin: scheme://host[:port], lower case, no
// path. Plain http is allowed only for loopback hosts (local development).
func Origin(s string) (string, error) {
	u, err := url.Parse(strings.TrimSpace(s))
	if err != nil || u.Host == "" || u.Opaque != "" {
		return "", fmt.Errorf("%q is not an origin", s)
	}
	if u.User != nil || (u.Path != "" && u.Path != "/") || u.RawQuery != "" || u.Fragment != "" || strings.Contains(u.Host, "*") {
		return "", fmt.Errorf("%q must be scheme://host[:port] only", s)
	}
	scheme := strings.ToLower(u.Scheme)
	switch {
	case scheme == "https":
	case scheme == "http" && IsLoopback(u.Hostname()):
	default:
		return "", fmt.Errorf("%q must use https (http only for localhost)", s)
	}
	return scheme + "://" + strings.ToLower(u.Host), nil
}
