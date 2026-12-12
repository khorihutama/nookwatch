// Package token issues and checks device credentials and random identifiers.
//
// A device token has the form "nw1.<device_id>.<secret>". The server keeps only
// the SHA-256 hash of the secret, so a copy of the database cannot be replayed
// as a token. The device id prefix lets the server find the row without
// scanning, and the secret is compared in constant time.
package token

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"strings"
)

const prefix = "nw1"

// NewID returns a random identifier such as "dev_3f9c...": 128 bits of entropy.
func NewID(kind string) string {
	b := make([]byte, 16)
	if _, err := rand.Read(b); err != nil {
		panic("token: crypto/rand failed: " + err.Error())
	}
	return kind + "_" + hex.EncodeToString(b)
}

// Secret returns 256 random bits, base64url encoded without padding.
func Secret() string {
	b := make([]byte, 32)
	if _, err := rand.Read(b); err != nil {
		panic("token: crypto/rand failed: " + err.Error())
	}
	return base64.RawURLEncoding.EncodeToString(b)
}

// Issue creates a token bound to deviceID and returns it with the hash to store.
func Issue(deviceID string) (tok string, hash []byte) {
	s := Secret()
	return prefix + "." + deviceID + "." + s, Hash(s)
}

// Parse splits a token into the device id and the secret.
func Parse(tok string) (deviceID, secret string, ok bool) {
	if len(tok) > 256 {
		return "", "", false
	}
	parts := strings.Split(tok, ".")
	if len(parts) != 3 || parts[0] != prefix || parts[1] == "" || parts[2] == "" {
		return "", "", false
	}
	if !strings.HasPrefix(parts[1], "dev_") {
		return "", "", false
	}
	return parts[1], parts[2], true
}

// Hash returns the SHA-256 digest of a secret.
func Hash(secret string) []byte {
	h := sha256.Sum256([]byte(secret))
	return h[:]
}

// Equal compares two digests in constant time.
func Equal(a, b []byte) bool {
	return len(a) == len(b) && subtle.ConstantTimeCompare(a, b) == 1
}
