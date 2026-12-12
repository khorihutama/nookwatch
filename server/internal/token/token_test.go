package token

import (
	"strings"
	"testing"
)

func TestIssueAndParse(t *testing.T) {
	id := NewID("dev")
	tok, hash := Issue(id)
	gotID, secret, ok := Parse(tok)
	if !ok || gotID != id {
		t.Fatalf("Parse(%q) = %q, %v", tok, gotID, ok)
	}
	if !Equal(Hash(secret), hash) {
		t.Fatal("hash of parsed secret does not match the issued hash")
	}
	if strings.Contains(string(hash), secret) {
		t.Fatal("hash must not contain the secret")
	}
}

func TestSecretsAreUnique(t *testing.T) {
	seen := map[string]bool{}
	for range 1000 {
		s := Secret()
		if len(s) != 43 || seen[s] {
			t.Fatalf("bad or repeated secret %q", s)
		}
		seen[s] = true
	}
}

func TestParseRejectsMalformedTokens(t *testing.T) {
	for _, tok := range []string{
		"",
		"nw1",
		"nw1..secret",
		"nw1.dev_x.",
		"nw2.dev_x.secret",
		"nw1.room_x.secret",
		"nw1.dev_x.secret.extra",
		"nw1.dev_x." + strings.Repeat("a", 300),
	} {
		if _, _, ok := Parse(tok); ok {
			t.Errorf("Parse(%q) accepted a malformed token", tok)
		}
	}
}

func TestEqual(t *testing.T) {
	a := Hash("one")
	if !Equal(a, Hash("one")) || Equal(a, Hash("two")) || Equal(a, a[:5]) {
		t.Fatal("Equal returned a wrong result")
	}
}
