package turn

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/sha1"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"
)

// ICEServer is one entry of RTCConfiguration.iceServers.
type ICEServer struct {
	URLs       []string `json:"urls"`
	Username   string   `json:"username,omitempty"`
	Credential string   `json:"credential,omitempty"`
}

// Provider issues ICE servers for one device.
type Provider interface {
	// Name is the adapter name shown to clients, e.g. "stun-only".
	Name() string
	// ICEServers returns the servers for deviceID. Credentials, if any, are
	// short-lived and must never be logged.
	ICEServers(ctx context.Context, deviceID string) ([]ICEServer, error)
	// TTL is how long issued credentials stay valid (0 when there are none).
	TTL() time.Duration
}

// Adapter names accepted in Config.Provider.
const (
	StunOnly   = "stun-only"
	Cloudflare = "cloudflare"
	Metered    = "metered"
	CoturnHMAC = "coturn-hmac"
)

// DefaultSTUN is used by stun-only when no STUN URL is configured.
const DefaultSTUN = "stun:stun.cloudflare.com:3478"

// Config selects and configures one adapter. Secrets come from the
// environment and are never compiled in.
type Config struct {
	Provider string
	STUNURLs []string
	TTL      time.Duration

	CloudflareKeyID    string
	CloudflareKeyToken string

	MeteredApp    string
	MeteredAPIKey string

	CoturnURLs   []string
	CoturnSecret string
}

// New builds the configured adapter. It fails closed: a managed provider
// with missing or malformed settings is an error, never a silent fallback.
func New(cfg Config, client *http.Client) (Provider, error) {
	if client == nil {
		client = NewHTTPClient()
	}
	if cfg.TTL <= 0 {
		cfg.TTL = time.Hour
	}
	if cfg.TTL < time.Minute || cfg.TTL > 24*time.Hour {
		return nil, errors.New("turn: TTL must be between 1 minute and 24 hours")
	}
	stun := cfg.STUNURLs
	if len(stun) == 0 {
		stun = []string{DefaultSTUN}
	}
	for _, u := range stun {
		if err := ValidateURI(u); err != nil || IsTURN(u) {
			return nil, fmt.Errorf("turn: STUN URL %q must be a valid stun: or stuns: URI", u)
		}
	}
	switch cfg.Provider {
	case "", StunOnly:
		return stunOnly{urls: stun}, nil
	case Cloudflare:
		if !keyIDPattern.MatchString(cfg.CloudflareKeyID) || cfg.CloudflareKeyToken == "" {
			return nil, errors.New("turn: cloudflare needs NW_CF_TURN_KEY_ID (letters, digits, - or _) and NW_CF_TURN_KEY_TOKEN")
		}
		return &cloudflare{base: "https://rtc.live.cloudflare.com", keyID: cfg.CloudflareKeyID, token: cfg.CloudflareKeyToken, ttl: cfg.TTL, client: client}, nil
	case Metered:
		if !appPattern.MatchString(cfg.MeteredApp) || cfg.MeteredAPIKey == "" {
			return nil, errors.New("turn: metered needs NW_METERED_APP (subdomain only) and NW_METERED_API_KEY")
		}
		return &metered{base: "https://" + cfg.MeteredApp + ".metered.live", apiKey: cfg.MeteredAPIKey, ttl: cfg.TTL, client: client}, nil
	case CoturnHMAC:
		if len(cfg.CoturnSecret) < 32 {
			return nil, errors.New("turn: coturn-hmac needs NW_COTURN_SECRET of at least 32 characters")
		}
		if len(cfg.CoturnURLs) == 0 {
			return nil, errors.New("turn: coturn-hmac needs NW_COTURN_URLS")
		}
		hasTURN := false
		for _, u := range cfg.CoturnURLs {
			if err := ValidateURI(u); err != nil {
				return nil, fmt.Errorf("turn: NW_COTURN_URLS: %w", err)
			}
			hasTURN = hasTURN || IsTURN(u)
		}
		if !hasTURN {
			return nil, errors.New("turn: NW_COTURN_URLS needs at least one turn: or turns: URI")
		}
		return &coturn{stun: stun, urls: cfg.CoturnURLs, secret: []byte(cfg.CoturnSecret), ttl: cfg.TTL, now: time.Now}, nil
	default:
		return nil, fmt.Errorf("turn: unknown provider %q (want stun-only, cloudflare, metered or coturn-hmac)", cfg.Provider)
	}
}

// NewHTTPClient returns the client used for provider APIs: short timeout and
// no redirects, so a provider response cannot steer the server elsewhere.
func NewHTTPClient() *http.Client {
	return &http.Client{
		Timeout: 5 * time.Second,
		CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
}

var (
	keyIDPattern = regexp.MustCompile(`^[A-Za-z0-9_-]{8,128}$`)
	appPattern   = regexp.MustCompile(`^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$`)
)

// ---------- stun-only ----------

type stunOnly struct{ urls []string }

func (stunOnly) Name() string       { return StunOnly }
func (stunOnly) TTL() time.Duration { return 0 }
func (s stunOnly) ICEServers(context.Context, string) ([]ICEServer, error) {
	return []ICEServer{{URLs: append([]string(nil), s.urls...)}}, nil
}

// ---------- coturn-hmac ----------

// coturn implements the TURN REST API scheme: username "<expiry>:<device>",
// credential base64(HMAC-SHA1(secret, username)).
type coturn struct {
	stun   []string
	urls   []string
	secret []byte
	ttl    time.Duration
	now    func() time.Time
}

func (*coturn) Name() string         { return CoturnHMAC }
func (c *coturn) TTL() time.Duration { return c.ttl }
func (c *coturn) ICEServers(_ context.Context, deviceID string) ([]ICEServer, error) {
	user := strconv.FormatInt(c.now().Add(c.ttl).Unix(), 10) + ":" + deviceID
	mac := hmac.New(sha1.New, c.secret)
	mac.Write([]byte(user))
	cred := base64.StdEncoding.EncodeToString(mac.Sum(nil))
	return []ICEServer{
		{URLs: append([]string(nil), c.stun...)},
		{URLs: append([]string(nil), c.urls...), Username: user, Credential: cred},
	}, nil
}

// ---------- managed providers ----------

// maxBody caps provider responses.
const maxBody = 64 << 10

// errProvider hides transport details: a *url.Error would print the request
// URL, and Metered puts its API key in the query string.
var errProvider = errors.New("turn: provider request failed")

func doJSON(client *http.Client, req *http.Request, okStatus ...int) ([]byte, error) {
	resp, err := client.Do(req)
	if err != nil {
		return nil, errProvider
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(io.LimitReader(resp.Body, maxBody+1))
	if err != nil || len(body) > maxBody {
		return nil, errProvider
	}
	for _, s := range okStatus {
		if resp.StatusCode == s {
			return body, nil
		}
	}
	return nil, fmt.Errorf("turn: provider answered HTTP %d", resp.StatusCode)
}

// rawServer accepts "urls" as a string or a list, as RTCIceServer does.
type rawServer struct {
	URLs       json.RawMessage `json:"urls"`
	Username   string          `json:"username"`
	Credential string          `json:"credential"`
}

// clean keeps only valid URIs and drops entries left empty. TURN entries
// without credentials are dropped too, since they cannot allocate.
func clean(raw []rawServer) ([]ICEServer, error) {
	var out []ICEServer
	for _, r := range raw {
		var urls []string
		if err := json.Unmarshal(r.URLs, &urls); err != nil {
			var one string
			if json.Unmarshal(r.URLs, &one) != nil {
				continue
			}
			urls = []string{one}
		}
		var keep []string
		relay := false
		for _, u := range urls {
			if ValidateURI(u) == nil {
				keep = append(keep, u)
				relay = relay || IsTURN(u)
			}
		}
		if len(keep) == 0 || relay && (r.Username == "" || r.Credential == "") {
			continue
		}
		s := ICEServer{URLs: keep}
		if relay {
			s.Username, s.Credential = r.Username, r.Credential
		}
		out = append(out, s)
	}
	if len(out) == 0 {
		return nil, errors.New("turn: provider returned no usable ICE servers")
	}
	return out, nil
}

type cloudflare struct {
	base, keyID, token string
	ttl                time.Duration
	client             *http.Client
}

func (*cloudflare) Name() string         { return Cloudflare }
func (c *cloudflare) TTL() time.Duration { return c.ttl }
func (c *cloudflare) ICEServers(ctx context.Context, _ string) ([]ICEServer, error) {
	body, _ := json.Marshal(map[string]int{"ttl": int(c.ttl.Seconds())})
	u := c.base + "/v1/turn/keys/" + url.PathEscape(c.keyID) + "/credentials/generate-ice-servers"
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, u, bytes.NewReader(body))
	if err != nil {
		return nil, errProvider
	}
	req.Header.Set("Authorization", "Bearer "+c.token)
	req.Header.Set("Content-Type", "application/json")
	data, err := doJSON(c.client, req, http.StatusCreated, http.StatusOK)
	if err != nil {
		return nil, err
	}
	var resp struct {
		ICEServers []rawServer `json:"iceServers"`
	}
	if err := json.Unmarshal(data, &resp); err != nil {
		return nil, errors.New("turn: cloudflare returned malformed JSON")
	}
	return clean(resp.ICEServers)
}

type metered struct {
	base, apiKey string
	ttl          time.Duration
	client       *http.Client
}

func (*metered) Name() string         { return Metered }
func (m *metered) TTL() time.Duration { return m.ttl }
func (m *metered) ICEServers(ctx context.Context, _ string) ([]ICEServer, error) {
	u := m.base + "/api/v1/turn/credentials?apiKey=" + url.QueryEscape(m.apiKey)
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
	if err != nil {
		return nil, errProvider
	}
	data, err := doJSON(m.client, req, http.StatusOK)
	if err != nil {
		return nil, err
	}
	var raw []rawServer
	if err := json.Unmarshal(data, &raw); err != nil {
		return nil, errors.New("turn: metered returned malformed JSON")
	}
	return clean(raw)
}

// SplitList parses a comma-separated list, trimming blanks.
func SplitList(s string) []string {
	var out []string
	for _, p := range strings.Split(s, ",") {
		if p = strings.TrimSpace(p); p != "" {
			out = append(out, p)
		}
	}
	return out
}
