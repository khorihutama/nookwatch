// Package turn chooses the ICE servers that cameras and viewers use.
//
// A Provider issues the list per device. Four adapters exist: stun-only (the
// default, no relay cost), cloudflare and metered (managed TURN with
// credentials fetched from the provider API), and coturn-hmac (self-hosted
// TURN with the TURN REST API shared-secret scheme).
//
// The server never accepts ICE servers from clients. Bring-your-own TURN
// settings stay on the client device and are merged there.
package turn

import (
	"errors"
	"net"
	"strconv"
	"strings"
)

// ErrBadURI is wrapped by every URI validation failure.
var ErrBadURI = errors.New("invalid ICE server URI")

func uriErr(msg string) error { return errors.Join(ErrBadURI, errors.New(msg)) }

// ValidateURI accepts only stun:, stuns:, turn: and turns: URIs (RFC 7064 and
// RFC 7065): host, optional port, and for TURN an optional transport.
// It rejects other schemes, whitespace, user info and empty hosts.
func ValidateURI(s string) error {
	if s == "" {
		return uriErr("empty URI")
	}
	if len(s) > 512 {
		return uriErr("URI too long")
	}
	for _, r := range s {
		if r <= ' ' || r == 0x7f || r > 0x7e {
			return uriErr("URI must not contain spaces or control characters")
		}
	}
	scheme, rest, ok := strings.Cut(s, ":")
	if !ok {
		return uriErr("missing scheme")
	}
	isTURN := scheme == "turn" || scheme == "turns"
	if !isTURN && scheme != "stun" && scheme != "stuns" {
		return uriErr("scheme must be stun, stuns, turn or turns")
	}
	hostport, query, hasQuery := strings.Cut(rest, "?")
	if hasQuery {
		if !isTURN {
			return uriErr("stun URIs take no query")
		}
		if query != "transport=udp" && query != "transport=tcp" {
			return uriErr("only transport=udp or transport=tcp is allowed")
		}
	}
	if hostport == "" {
		return uriErr("missing host")
	}
	if strings.HasPrefix(hostport, "//") || strings.ContainsAny(hostport, "@/#") {
		return uriErr("host must not contain //, @, / or #")
	}
	host, port := hostport, ""
	if strings.HasPrefix(hostport, "[") {
		end := strings.Index(hostport, "]")
		if end < 0 {
			return uriErr("unclosed IPv6 literal")
		}
		host = hostport[1:end]
		if ip := net.ParseIP(host); ip == nil || ip.To4() != nil {
			return uriErr("bad IPv6 literal")
		}
		switch tail := hostport[end+1:]; {
		case tail == "":
		case strings.HasPrefix(tail, ":"):
			port = tail[1:]
			if port == "" {
				return uriErr("empty port")
			}
		default:
			return uriErr("unexpected text after IPv6 literal")
		}
	} else {
		if h, p, found := strings.Cut(hostport, ":"); found {
			host, port = h, p
			if port == "" {
				return uriErr("empty port")
			}
		}
		if !validHostname(host) {
			return uriErr("bad host name")
		}
	}
	if port != "" {
		n, err := strconv.Atoi(port)
		if err != nil || n < 1 || n > 65535 || port[0] == '0' {
			return uriErr("port must be 1 to 65535")
		}
	}
	return nil
}

func validHostname(h string) bool {
	if h == "" || len(h) > 253 {
		return false
	}
	for _, label := range strings.Split(h, ".") {
		if label == "" || len(label) > 63 || label[0] == '-' || label[len(label)-1] == '-' {
			return false
		}
		for i := 0; i < len(label); i++ {
			c := label[i]
			if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '-') {
				return false
			}
		}
	}
	return true
}

// IsTURN reports whether a valid URI is a relay (turn: or turns:) URI.
func IsTURN(s string) bool { return strings.HasPrefix(s, "turn:") || strings.HasPrefix(s, "turns:") }
