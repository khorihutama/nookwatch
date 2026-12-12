package signal

import (
	"context"
	"errors"
	"net"
	"net/http"
	"strconv"
	"time"

	"github.com/coder/websocket"
	"github.com/khorihutama/nookwatch/server/internal/ratelimit"
	"github.com/khorihutama/nookwatch/server/internal/store"
)

// Options configure the WebSocket endpoint.
type Options struct {
	// ClientIP returns the address used for rate limits and the audit log.
	ClientIP func(*http.Request) string
	// OriginAllowed decides whether a browser Origin may connect. Requests
	// without an Origin header (native apps) are always allowed to try;
	// they still need a valid token.
	OriginAllowed func(origin string, r *http.Request) bool
	// Handshakes limits upgrade attempts per IP.
	Handshakes *ratelimit.Window
	// AuthFailures blocks an IP after repeated bad tokens.
	AuthFailures *ratelimit.Window
	// MessagesPerWindow and MessageWindow bound each connection's traffic.
	MessagesPerWindow int
	MessageWindow     time.Duration
	// AuthTimeout is how long a new connection has to authenticate.
	AuthTimeout time.Duration
	// IdleTimeout closes a connection that sends nothing (clients ping).
	IdleTimeout time.Duration
}

func (o *Options) defaults() {
	if o.ClientIP == nil {
		o.ClientIP = func(r *http.Request) string {
			host, _, err := net.SplitHostPort(r.RemoteAddr)
			if err != nil {
				return ratelimit.NormalizeIP(r.RemoteAddr)
			}
			return ratelimit.NormalizeIP(host)
		}
	}
	if o.OriginAllowed == nil {
		o.OriginAllowed = func(string, *http.Request) bool { return false }
	}
	if o.Handshakes == nil {
		o.Handshakes = ratelimit.New(30, time.Minute, nil)
	}
	if o.AuthFailures == nil {
		o.AuthFailures = ratelimit.New(5, 5*time.Minute, nil)
	}
	if o.MessagesPerWindow == 0 {
		o.MessagesPerWindow, o.MessageWindow = 200, 10*time.Second
	}
	if o.AuthTimeout == 0 {
		o.AuthTimeout = 10 * time.Second
	}
	if o.IdleTimeout == 0 {
		o.IdleTimeout = 75 * time.Second
	}
}

// maxMessage caps one WebSocket message (an SDP plus JSON framing).
const maxMessage = 48 << 10

// Handler returns the WebSocket endpoint.
func (h *Hub) Handler(opts Options) http.Handler {
	opts.defaults()
	// Bound EvRateLimited rows written to the append-only SQLite audit log so
	// repeated 429 requests from one IP cannot flood disk or the write queue.
	rateAudit := ratelimit.New(1, time.Minute, nil)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ip := opts.ClientIP(r)
		if origin := r.Header.Get("Origin"); origin != "" && !opts.OriginAllowed(origin, r) {
			http.Error(w, "origin not allowed", http.StatusForbidden)
			return
		}
		blocked := opts.AuthFailures.Blocked(ip)
		if blocked || !opts.Handshakes.Allow(ip) {
			if rateAudit.Allow(ip) {
				h.flush(pending{{Event: store.EvRateLimited, Detail: "websocket handshake", IP: ip, UserAgent: r.UserAgent()}})
			}
			wait := opts.Handshakes.RetryAfter(ip)
			if blocked {
				wait = opts.AuthFailures.RetryAfter(ip)
			}
			w.Header().Set("Retry-After", strconv.Itoa(int(wait.Seconds())))
			http.Error(w, "too many requests", http.StatusTooManyRequests)
			return
		}
		// The origin was checked above with the full scheme://host:port.
		conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{InsecureSkipVerify: true})
		if err != nil {
			return
		}
		conn.SetReadLimit(maxMessage)
		h.serve(conn, ip, r.UserAgent(), opts)
	})
}

func (h *Hub) serve(conn *websocket.Conn, ip, ua string, opts Options) {
	defer conn.CloseNow()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	dev, err := h.authenticate(ctx, conn, ip, ua, opts)
	if err != nil {
		return
	}
	p := newPeer(dev, ip, ua)
	writerDone := make(chan struct{})
	go func() {
		defer close(writerDone)
		p.writeLoop(ctx, conn)
	}()
	if !h.join(ctx, p) {
		p.revoked.Store(true)
		p.shutdown(CloseRevoked, "session revoked")
		<-writerDone
		return
	}
	_ = h.store.Touch(ctx, dev.ID)

	h.readLoop(ctx, conn, p, opts)

	p.shutdown(websocket.StatusNormalClosure, "")
	<-writerDone
	h.leave(p)
}

// authenticate waits for {"type":"auth","token":...} as the first message.
func (h *Hub) authenticate(ctx context.Context, conn *websocket.Conn, ip, ua string, opts Options) (store.Device, error) {
	actx, cancel := context.WithTimeout(ctx, opts.AuthTimeout)
	defer cancel()
	fail := func(code websocket.StatusCode, reason, detail string) (store.Device, error) {
		opts.AuthFailures.Fail(ip)
		h.flush(pending{{Event: store.EvAuthFailed, Detail: detail, IP: ip, UserAgent: ua}})
		_ = conn.Close(code, reason)
		return store.Device{}, errors.New(reason)
	}
	typ, data, err := conn.Read(actx)
	if err != nil {
		return fail(CloseUnauthorized, "authentication timeout", "websocket tanpa auth")
	}
	m, err := Decode(data)
	if typ != websocket.MessageText || err != nil || m.Type != TypeAuth || m.Token == "" || m.To != "" || m.SDP != "" || m.Candidate != nil || m.DeviceID != "" || m.Facing != "" {
		return fail(CloseProtocol, "first message must be auth", "pesan pertama bukan auth")
	}
	dev, err := h.store.Authenticate(actx, m.Token)
	switch {
	case errors.Is(err, store.ErrRevoked):
		return fail(CloseRevoked, "session revoked", "token dicabut")
	case err != nil:
		return fail(CloseUnauthorized, "unauthorized", "token tidak sah")
	}
	return dev, nil
}

func (h *Hub) readLoop(ctx context.Context, conn *websocket.Conn, p *Peer, opts Options) {
	budget := ratelimit.New(opts.MessagesPerWindow, opts.MessageWindow, nil)
	for {
		select {
		case <-p.quit:
			return
		default:
		}
		rctx, cancel := context.WithTimeout(ctx, opts.IdleTimeout)
		typ, data, err := conn.Read(rctx)
		cancel()
		if err != nil {
			return
		}
		if p.revoked.Load() {
			return
		}
		if !budget.Allow("") {
			h.flush(pending{event(p, store.EvRateLimited, "pesan websocket")})
			p.enqueue(errMsg(CodeRateLimited, "", "too many messages"))
			p.shutdown(CloseRateLimited, "rate limited")
			return
		}
		if typ != websocket.MessageText {
			p.enqueue(errMsg(CodeBadMessage, "", "text messages only"))
			continue
		}
		m, err := Decode(data)
		if err != nil {
			p.enqueue(errMsg(CodeBadMessage, "", "malformed message"))
			continue
		}
		if reply := h.handle(p, m); reply != nil {
			p.enqueue(*reply)
		}
	}
}

// writeLoop sends queued messages; on shutdown it flushes the queue and
// closes with the recorded code.
func (p *Peer) writeLoop(ctx context.Context, conn *websocket.Conn) {
	write := func(data []byte) bool {
		wctx, cancel := context.WithTimeout(ctx, 10*time.Second)
		defer cancel()
		return conn.Write(wctx, websocket.MessageText, data) == nil
	}
	for {
		select {
		case data := <-p.send:
			if !write(data) {
				p.shutdown(websocket.StatusGoingAway, "write failed")
				conn.CloseNow()
				return
			}
		case <-p.quit:
			for {
				select {
				case data := <-p.send:
					if !write(data) {
						conn.CloseNow()
						return
					}
				default:
					_ = conn.Close(p.code, p.reason)
					return
				}
			}
		}
	}
}
