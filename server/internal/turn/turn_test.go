package turn

import (
	"context"
	"crypto/hmac"
	"crypto/sha1"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestValidateURIAccepts(t *testing.T) {
	for _, u := range []string{
		"stun:stun.l.google.com:19302",
		"stun:stun.cloudflare.com",
		"stuns:stun.example.com:5349",
		"turn:turn.example.com:3478?transport=udp",
		"turn:turn.example.com:3478?transport=tcp",
		"turns:turn.example.com:443?transport=tcp",
		"turn:192.0.2.10:3478",
		"turn:[2001:db8::1]:3478",
		"stun:[2001:db8::1]",
	} {
		if err := ValidateURI(u); err != nil {
			t.Errorf("ValidateURI(%q) = %v, want ok", u, err)
		}
	}
}

func TestValidateURIRejects(t *testing.T) {
	for _, u := range []string{
		"",
		"http://turn.example.com",
		"https://turn.example.com",
		"ws://turn.example.com",
		"wss://turn.example.com",
		"javascript:alert(1)",
		"turn.example.com:3478",
		"turn:",
		"turn: host",
		"turn:host name",
		"turn:host\t",
		"turn:host\n",
		"turn://turn.example.com",
		"turn:user@turn.example.com",
		"turn:turn.example.com/path",
		"turn:turn.example.com:0",
		"turn:turn.example.com:65536",
		"turn:turn.example.com:",
		"turn:turn.example.com:abc",
		"turn:turn.example.com?transport=sctp",
		"turn:turn.example.com?foo=bar",
		"stun:stun.example.com?transport=udp",
		"STUN:stun.example.com",
		"turn:-bad.example.com",
		"turn:[192.0.2.1]",
		"turn:[2001:db8::1",
		"turn:exämple.com",
		"turn:" + strings.Repeat("a", 600),
	} {
		if err := ValidateURI(u); !errors.Is(err, ErrBadURI) {
			t.Errorf("ValidateURI(%q) = %v, want ErrBadURI", u, err)
		}
	}
}

func TestNewFailsClosed(t *testing.T) {
	cases := map[string]Config{
		"unknown provider":       {Provider: "twilio"},
		"cloudflare missing key": {Provider: Cloudflare, CloudflareKeyToken: "t"},
		"cloudflare bad key id":  {Provider: Cloudflare, CloudflareKeyID: "../../evil", CloudflareKeyToken: "t"},
		"cloudflare no token":    {Provider: Cloudflare, CloudflareKeyID: "0123456789abcdef"},
		"metered missing app":    {Provider: Metered, MeteredAPIKey: "k"},
		"metered host injection": {Provider: Metered, MeteredApp: "evil.com#", MeteredAPIKey: "k"},
		"metered dotted app":     {Provider: Metered, MeteredApp: "a.b", MeteredAPIKey: "k"},
		"metered no key":         {Provider: Metered, MeteredApp: "nook"},
		"coturn short secret":    {Provider: CoturnHMAC, CoturnSecret: "short", CoturnURLs: []string{"turn:turn.example.com"}},
		"coturn no urls":         {Provider: CoturnHMAC, CoturnSecret: strings.Repeat("s", 32)},
		"coturn bad url":         {Provider: CoturnHMAC, CoturnSecret: strings.Repeat("s", 32), CoturnURLs: []string{"http://turn.example.com"}},
		"coturn stun only":       {Provider: CoturnHMAC, CoturnSecret: strings.Repeat("s", 32), CoturnURLs: []string{"stun:turn.example.com"}},
		"turn url as stun":       {Provider: StunOnly, STUNURLs: []string{"turn:turn.example.com"}},
		"ttl too long":           {Provider: StunOnly, TTL: 48 * time.Hour},
	}
	for name, cfg := range cases {
		if p, err := New(cfg, nil); err == nil {
			t.Errorf("%s: New returned %T, want error", name, p)
		}
	}
}

func TestStunOnlyIsDefault(t *testing.T) {
	p, err := New(Config{}, nil)
	if err != nil {
		t.Fatal(err)
	}
	got, _ := p.ICEServers(context.Background(), "dev_x")
	if p.Name() != StunOnly || len(got) != 1 || got[0].URLs[0] != DefaultSTUN || got[0].Credential != "" {
		t.Fatalf("stun-only = %s %+v", p.Name(), got)
	}
}

func TestCoturnHMAC(t *testing.T) {
	secret := strings.Repeat("k", 40)
	p, err := New(Config{Provider: CoturnHMAC, CoturnSecret: secret, CoturnURLs: []string{"turns:turn.example.com:5349?transport=tcp"}, TTL: 10 * time.Minute}, nil)
	if err != nil {
		t.Fatal(err)
	}
	p.(*coturn).now = func() time.Time { return time.Unix(1_800_000_000, 0) }
	got, _ := p.ICEServers(context.Background(), "dev_abc")
	relay := got[1]
	if relay.Username != "1800000600:dev_abc" {
		t.Fatalf("username = %q", relay.Username)
	}
	mac := hmac.New(sha1.New, []byte(secret))
	mac.Write([]byte(relay.Username))
	if want := base64.StdEncoding.EncodeToString(mac.Sum(nil)); relay.Credential != want {
		t.Fatalf("credential = %q, want %q", relay.Credential, want)
	}
	if strings.Contains(relay.Credential, secret) {
		t.Fatal("credential leaks the shared secret")
	}
}

func TestCloudflareIssuesCredentials(t *testing.T) {
	var gotAuth, gotPath string
	var gotBody map[string]int
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotAuth, gotPath = r.Header.Get("Authorization"), r.URL.Path
		json.NewDecoder(r.Body).Decode(&gotBody)
		w.WriteHeader(http.StatusCreated)
		io.WriteString(w, `{"iceServers":[
			{"urls":["stun:stun.cloudflare.com:3478","http://evil.example"]},
			{"urls":["turn:turn.cloudflare.com:3478?transport=udp","turns:turn.cloudflare.com:443?transport=tcp","ws://evil.example"],"username":"u1","credential":"c1"}]}`)
	}))
	defer srv.Close()

	p, err := New(Config{Provider: Cloudflare, CloudflareKeyID: "0123456789abcdef", CloudflareKeyToken: "cf-token", TTL: time.Hour}, srv.Client())
	if err != nil {
		t.Fatal(err)
	}
	p.(*cloudflare).base = srv.URL
	got, err := p.ICEServers(context.Background(), "dev_x")
	if err != nil {
		t.Fatal(err)
	}
	if gotAuth != "Bearer cf-token" || gotPath != "/v1/turn/keys/0123456789abcdef/credentials/generate-ice-servers" || gotBody["ttl"] != 3600 {
		t.Fatalf("request auth=%q path=%q body=%v", gotAuth, gotPath, gotBody)
	}
	if len(got) != 2 || len(got[0].URLs) != 1 || len(got[1].URLs) != 2 || got[1].Username != "u1" {
		t.Fatalf("servers not filtered: %+v", got)
	}
}

func TestMeteredParsesArrayAndHidesKey(t *testing.T) {
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Query().Get("apiKey") != "secret-key" {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		io.WriteString(w, `[{"urls":"stun:relay.example.com:80"},
			{"urls":"turn:relay.example.com:80","username":"u","credential":"c"},
			{"urls":"turn:relay.example.com:443"}]`)
	}))
	p, err := New(Config{Provider: Metered, MeteredApp: "nookwatch", MeteredAPIKey: "secret-key"}, srv.Client())
	if err != nil {
		t.Fatal(err)
	}
	p.(*metered).base = srv.URL
	got, err := p.ICEServers(context.Background(), "dev_x")
	if err != nil {
		t.Fatal(err)
	}
	if len(got) != 2 || got[1].Credential != "c" {
		t.Fatalf("got %+v, want stun plus one credentialed turn", got)
	}

	srv.Close() // now the request fails at the transport
	_, err = p.ICEServers(context.Background(), "dev_x")
	if err == nil || strings.Contains(err.Error(), "secret-key") {
		t.Fatalf("transport error must not echo the API key: %v", err)
	}
}

func TestProviderRedirectIsNotFollowed(t *testing.T) {
	hit := false
	target := httptest.NewTLSServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) { hit = true }))
	defer target.Close()
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, target.URL, http.StatusFound)
	}))
	defer srv.Close()
	client := NewHTTPClient()
	client.Transport = srv.Client().Transport
	p, _ := New(Config{Provider: Metered, MeteredApp: "nookwatch", MeteredAPIKey: "k"}, client)
	p.(*metered).base = srv.URL
	if _, err := p.ICEServers(context.Background(), "dev_x"); err == nil || hit {
		t.Fatalf("redirect followed (hit=%v, err=%v)", hit, err)
	}
}

func TestProviderRejectsOversizedOrEmptyAnswers(t *testing.T) {
	for name, body := range map[string]string{
		"oversized": `[` + strings.Repeat(`{"urls":"stun:a.example.com"},`, 4000) + `{"urls":"stun:a.example.com"}]`,
		"empty":     `[]`,
		"all bad":   `[{"urls":"http://a.example.com"}]`,
		"not json":  `<html>`,
	} {
		srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { io.WriteString(w, body) }))
		p, _ := New(Config{Provider: Metered, MeteredApp: "nookwatch", MeteredAPIKey: "k"}, srv.Client())
		p.(*metered).base = srv.URL
		if _, err := p.ICEServers(context.Background(), "dev_x"); err == nil {
			t.Errorf("%s: want error", name)
		}
		srv.Close()
	}
}

func TestSplitList(t *testing.T) {
	got := SplitList(" stun:a.example.com , ,turn:b.example.com ")
	if len(got) != 2 || got[0] != "stun:a.example.com" || got[1] != "turn:b.example.com" {
		t.Fatalf("SplitList = %q", got)
	}
}
