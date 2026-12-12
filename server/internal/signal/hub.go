package signal

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"sync"
	"sync/atomic"
	"time"

	"github.com/coder/websocket"
	"github.com/khorihutama/nookwatch/server/internal/store"
)

// Store is the part of the database the hub needs.
type Store interface {
	Authenticate(ctx context.Context, tok string) (store.Device, error)
	Touch(ctx context.Context, deviceID string) error
	Append(ctx context.Context, e store.Event) error
	Device(ctx context.Context, roomID, deviceID string) (store.Device, error)
	Devices(ctx context.Context, roomID string) ([]store.Device, error)
	Revoke(ctx context.Context, roomID string, ids []string) ([]store.Device, error)
}

// WebSocket close codes used by the server.
const (
	CloseUnauthorized websocket.StatusCode = 4401
	CloseRevoked      websocket.StatusCode = 4403
	CloseReplaced     websocket.StatusCode = 4409
	CloseRateLimited  websocket.StatusCode = 4429
	CloseProtocol     websocket.StatusCode = 4400
	CloseSlow         websocket.StatusCode = 4408
)

// Peer is one authenticated WebSocket connection.
type Peer struct {
	Device store.Device
	IP     string
	UA     string

	send      chan []byte
	quit      chan struct{}
	closeOnce sync.Once
	code      websocket.StatusCode
	reason    string
	revoked   atomic.Bool
}

func newPeer(d store.Device, ip, ua string) *Peer {
	return &Peer{Device: d, IP: ip, UA: ua, send: make(chan []byte, 64), quit: make(chan struct{})}
}

// enqueue queues a message without blocking. A peer that cannot keep up is
// disconnected instead of stalling the room.
func (p *Peer) enqueue(m Outbound) {
	data, err := json.Marshal(m)
	if err != nil {
		return
	}
	select {
	case p.send <- data:
	default:
		p.shutdown(CloseSlow, "too slow")
	}
}

// shutdown asks the writer to flush queued messages and close.
func (p *Peer) shutdown(code websocket.StatusCode, reason string) {
	p.closeOnce.Do(func() {
		p.code, p.reason = code, reason
		close(p.quit)
	})
}

type room struct {
	camera       *Peer
	cameraFacing string
	viewers      map[string]*Peer
	watching     map[string]*Peer
	streamStart  time.Time
}

// Hub tracks connected peers per room. All routing happens under one mutex;
// audit rows are written after it is released.
type Hub struct {
	store Store
	log   *slog.Logger
	now   func() time.Time

	mu    sync.Mutex
	rooms map[string]*room
}

// NewHub returns a hub backed by st.
func NewHub(st Store, log *slog.Logger) *Hub {
	if log == nil {
		log = slog.New(slog.DiscardHandler)
	}
	return &Hub{store: st, log: log, now: time.Now, rooms: map[string]*room{}}
}

// pending collects audit events produced under the lock.
type pending []store.Event

func (h *Hub) flush(evs pending) {
	for _, e := range evs {
		if err := h.store.Append(context.Background(), e); err != nil {
			h.log.Error("audit append failed", "event", e.Event, "err", err)
		}
	}
}

func event(p *Peer, name, detail string) store.Event {
	return store.Event{RoomID: p.Device.RoomID, DeviceID: p.Device.ID, Event: name, Detail: detail, IP: p.IP, UserAgent: p.UA}
}

func (h *Hub) roomOf(id string) *room {
	r := h.rooms[id]
	if r == nil {
		r = &room{viewers: map[string]*Peer{}, watching: map[string]*Peer{}}
		h.rooms[id] = r
	}
	return r
}

func (r *room) current(p *Peer) bool {
	if p.Device.Role == store.RoleCamera {
		return r.camera == p
	}
	return r.viewers[p.Device.ID] == p
}

func (r *room) empty() bool { return r.camera == nil && len(r.viewers) == 0 }

// broadcast sends each peer of the room its view of the room state.
func (r *room) broadcast() {
	st := State{CameraOnline: r.camera != nil, Watching: len(r.watching), Limit: MaxViewers, ViewersOnline: len(r.viewers), CameraFacing: r.cameraFacing}
	if r.camera != nil {
		s := st
		r.camera.enqueue(Outbound{Type: TypeState, State: &s})
	}
	for id, v := range r.viewers {
		s := st
		s.YouWatching = r.watching[id] != nil
		v.enqueue(Outbound{Type: TypeState, State: &s})
	}
}

// join registers an authenticated peer. A second connection of the same
// device replaces the first. Revocation is rechecked while holding h.mu so a
// concurrent revoke cannot miss a peer between Authenticate and registration.
func (h *Hub) join(ctx context.Context, p *Peer) bool {
	var evs pending
	h.mu.Lock()
	jctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	latest, err := h.store.Device(jctx, p.Device.RoomID, p.Device.ID)
	cancel()
	if err != nil || latest.Revoked() {
		h.mu.Unlock()
		return false
	}
	r := h.roomOf(p.Device.RoomID)
	if p.Device.Role == store.RoleCamera {
		if old := r.camera; old != nil {
			h.cameraGone(r, old, "camera_replaced", &evs)
			old.shutdown(CloseReplaced, "replaced by a newer connection")
		}
		r.cameraFacing = ""
		r.camera = p
		evs = append(evs, event(p, store.EvCameraConnected, p.Device.Name))
	} else {
		if old := r.viewers[p.Device.ID]; old != nil {
			h.stopWatching(r, old, "viewer_replaced", &evs)
			old.shutdown(CloseReplaced, "replaced by a newer connection")
		}
		r.viewers[p.Device.ID] = p
		evs = append(evs, event(p, store.EvViewerConnected, p.Device.Name))
	}
	p.enqueue(Outbound{Type: TypeAuthOK, Device: &DeviceInfo{ID: p.Device.ID, Role: p.Device.Role, Name: p.Device.Name, RoomID: p.Device.RoomID}})
	r.broadcast()
	h.mu.Unlock()
	h.flush(evs)
	return true
}

// leave unregisters a peer whose connection ended.
func (h *Hub) leave(p *Peer) {
	var evs pending
	h.mu.Lock()
	r := h.rooms[p.Device.RoomID]
	if r != nil && r.current(p) {
		if p.Device.Role == store.RoleCamera {
			h.cameraGone(r, p, "camera_disconnected", &evs)
			r.camera = nil
			r.cameraFacing = ""
			evs = append(evs, event(p, store.EvCameraDisconnected, p.Device.Name))
		} else {
			h.stopWatching(r, p, "viewer_left", &evs)
			delete(r.viewers, p.Device.ID)
			evs = append(evs, event(p, store.EvViewerDisconnected, p.Device.Name))
		}
		r.broadcast()
		if r.empty() {
			delete(h.rooms, p.Device.RoomID)
		}
	}
	h.mu.Unlock()
	h.flush(evs)
}

// cameraGone ends every watch session when the camera connection ends.
func (h *Hub) cameraGone(r *room, cam *Peer, reason string, evs *pending) {
	if len(r.watching) == 0 {
		return
	}
	for id, v := range r.watching {
		v.enqueue(Outbound{Type: TypeCameraOffline, Reason: reason})
		delete(r.watching, id)
	}
	*evs = append(*evs, event(cam, store.EvStreamStopped, "kamera terputus · "+duration(h.now().Sub(r.streamStart))))
}

// stopWatching removes a viewer from the watch set and tells the camera.
// When the last viewer goes, the camera is told to stop its encoder.
func (h *Hub) stopWatching(r *room, v *Peer, reason string, evs *pending) {
	if r.watching[v.Device.ID] == nil {
		return
	}
	delete(r.watching, v.Device.ID)
	last := len(r.watching) == 0
	*evs = append(*evs, event(v, store.EvWatchStopped, v.Device.Name))
	if r.camera != nil {
		r.camera.enqueue(Outbound{Type: TypeStreamStop, ViewerID: v.Device.ID, Reason: reason, Last: last})
	}
	if last {
		cam := v
		if r.camera != nil {
			cam = r.camera
		}
		*evs = append(*evs, event(cam, store.EvStreamStopped, "kamera mati · "+duration(h.now().Sub(r.streamStart))))
	}
}

func duration(d time.Duration) string {
	d = d.Round(time.Second)
	if d < time.Minute {
		return fmt.Sprintf("%d dtk", int(d.Seconds()))
	}
	return fmt.Sprintf("%d mnt", int(d.Minutes()))
}

// handle routes one validated message. It returns the reply for the sender,
// or nil when there is none.
func (h *Hub) handle(p *Peer, m Inbound) *Outbound {
	if !Authorize(p.Device.Role, m.Type) {
		h.flush(pending{event(p, store.EvMessageRejected, "forbidden "+safeType(m.Type))})
		e := errMsg(CodeForbidden, safeType(m.Type), "message type not allowed for this device")
		return &e
	}
	if err := validate(m); err != nil {
		e := errMsg(CodeBadMessage, m.Type, "malformed "+m.Type)
		return &e
	}
	if m.Type == TypeRevoke || m.Type == TypeRevokeAll {
		return h.handleRevoke(p, m)
	}

	var evs pending
	defer func() { h.flush(evs) }()
	h.mu.Lock()
	defer h.mu.Unlock()

	r := h.rooms[p.Device.RoomID]
	if p.revoked.Load() {
		e := errMsg(CodeSessionRevoked, m.Type, "session revoked")
		return &e
	}
	if r == nil || !r.current(p) {
		e := errMsg(CodeUnauthorized, m.Type, "connection is no longer active")
		return &e
	}

	switch m.Type {
	case TypePing:
		return &Outbound{Type: TypePong}

	case TypeWatchStart:
		if r.camera == nil {
			e := errMsg(CodeCameraOffline, m.Type, "camera is offline")
			return &e
		}
		if r.watching[p.Device.ID] != nil {
			r.broadcast()
			return nil
		}
		if len(r.watching) >= MaxViewers {
			evs = append(evs, event(p, store.EvViewerLimit, p.Device.Name))
			e := errMsg(CodeViewerLimit, m.Type, fmt.Sprintf("only %d viewers may watch at once", MaxViewers))
			return &e
		}
		r.watching[p.Device.ID] = p
		first := len(r.watching) == 1
		if first {
			r.streamStart = h.now()
			evs = append(evs, event(r.camera, store.EvStreamStarted, "kamera menyala untuk "+p.Device.Name))
		}
		evs = append(evs, event(p, store.EvWatchStarted, p.Device.Name))
		r.camera.enqueue(Outbound{Type: TypeStreamStart, ViewerID: p.Device.ID, ViewerName: p.Device.Name, First: first})
		r.broadcast()
		return nil

	case TypeWatchStop:
		h.stopWatching(r, p, "viewer_stopped", &evs)
		r.broadcast()
		return nil

	case TypeCameraSwitch:
		if r.camera == nil {
			e := errMsg(CodeCameraOffline, m.Type, "camera is offline")
			return &e
		}
		if r.watching[p.Device.ID] == nil {
			e := errMsg(CodeNotWatching, m.Type, "start watching first")
			return &e
		}
		evs = append(evs, event(p, store.EvCameraSwitch, p.Device.Name))
		r.camera.enqueue(Outbound{Type: TypeCameraSwitch, From: p.Device.ID})
		return nil

	case TypeCameraFacing:
		r.cameraFacing = m.Facing
		r.broadcast()
		return nil

	case TypeOffer, TypeICE, TypeAnswer:
		return h.relay(r, p, m, &evs)
	}
	e := errMsg(CodeBadMessage, m.Type, "unsupported message")
	return &e
}

// relay forwards SDP and ICE between the camera and a watching viewer of
// the same room. Targets are looked up only inside the sender's room.
func (h *Hub) relay(r *room, p *Peer, m Inbound, evs *pending) *Outbound {
	out := Outbound{Type: m.Type, From: p.Device.ID, SDP: m.SDP, Candidate: m.Candidate}
	if p.Device.Role == store.RoleCamera {
		target := r.watching[m.To]
		if target == nil {
			code := CodeUnknownPeer
			if m.To != "" && r.viewers[m.To] != nil {
				code = CodeNotWatching
			} else {
				*evs = append(*evs, event(p, store.EvMessageRejected, "unknown peer "+safeType(m.Type)))
			}
			e := errMsg(code, m.Type, "target is not a watching viewer of this room")
			return &e
		}
		target.enqueue(out)
		return nil
	}
	// Viewer: only to the camera of its own room, only while watching.
	if r.camera == nil {
		e := errMsg(CodeCameraOffline, m.Type, "camera is offline")
		return &e
	}
	if m.To != "" && m.To != r.camera.Device.ID {
		*evs = append(*evs, event(p, store.EvMessageRejected, "viewer target "+safeType(m.Type)))
		e := errMsg(CodeForbidden, m.Type, "viewers may only signal their camera")
		return &e
	}
	if r.watching[p.Device.ID] == nil {
		e := errMsg(CodeNotWatching, m.Type, "start watching first")
		return &e
	}
	r.camera.enqueue(out)
	return nil
}

func safeType(t string) string {
	for _, c := range t {
		if !(c >= 'a' && c <= 'z' || c == '_') {
			return "?"
		}
	}
	return t
}

// ErrForbidden is returned when the actor may not revoke the target.
var ErrForbidden = errors.New("forbidden")

func (h *Hub) handleRevoke(p *Peer, m Inbound) *Outbound {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	var err error
	if m.Type == TypeRevokeAll {
		_, err = h.RevokeAll(ctx, p.Device, p.IP, p.UA)
	} else {
		_, err = h.RevokeOne(ctx, p.Device, m.DeviceID, p.IP, p.UA)
	}
	switch {
	case err == nil:
		return nil
	case errors.Is(err, store.ErrNotFound):
		e := errMsg(CodeNotFound, m.Type, "no such device in this room")
		return &e
	case errors.Is(err, ErrForbidden):
		e := errMsg(CodeForbidden, m.Type, "the camera cannot be revoked")
		return &e
	default:
		h.log.Error("revoke failed", "err", err)
		e := errMsg(CodeInternal, m.Type, "revoke failed")
		return &e
	}
}

// RevokeOne revokes one viewer of the actor's room. Cameras are never
// revoked this way, and devices of other rooms are reported as not found.
func (h *Hub) RevokeOne(ctx context.Context, actor store.Device, targetID, ip, ua string) ([]store.Device, error) {
	target, err := h.store.Device(ctx, actor.RoomID, targetID)
	if err != nil {
		return nil, err
	}
	if target.Role != store.RoleViewer {
		return nil, ErrForbidden
	}
	return h.revoke(ctx, actor, []string{target.ID}, ip, ua)
}

// RevokeAll revokes every viewer of the actor's room.
func (h *Hub) RevokeAll(ctx context.Context, actor store.Device, ip, ua string) ([]store.Device, error) {
	devs, err := h.store.Devices(ctx, actor.RoomID)
	if err != nil {
		return nil, err
	}
	var ids []string
	for _, d := range devs {
		if d.Role == store.RoleViewer && !d.Revoked() {
			ids = append(ids, d.ID)
		}
	}
	return h.revoke(ctx, actor, ids, ip, ua)
}

// revoke invalidates the tokens first, then cuts live connections, so a
// revoked session can neither continue nor reconnect.
func (h *Hub) revoke(ctx context.Context, actor store.Device, ids []string, ip, ua string) ([]store.Device, error) {
	changed, err := h.store.Revoke(ctx, actor.RoomID, ids)
	if err != nil {
		return nil, err
	}
	var evs pending
	h.mu.Lock()
	r := h.rooms[actor.RoomID]
	for _, d := range changed {
		evs = append(evs, store.Event{RoomID: actor.RoomID, DeviceID: d.ID, Event: store.EvSessionRevoked,
			Detail: d.Name + " · oleh " + actor.Name, IP: ip, UserAgent: ua})
		if r == nil {
			continue
		}
		if v := r.viewers[d.ID]; v != nil {
			v.revoked.Store(true)
			h.stopWatching(r, v, "viewer_revoked", &evs)
			delete(r.viewers, d.ID)
			v.enqueue(Outbound{Type: TypeSessionRevoked, By: actor.Name})
			v.shutdown(CloseRevoked, "session revoked")
		}
	}
	if r != nil {
		r.broadcast()
		if r.empty() {
			delete(h.rooms, actor.RoomID)
		}
	}
	h.mu.Unlock()
	h.flush(evs)
	return changed, nil
}

// Presence reports who is online and watching in a room.
func (h *Hub) Presence(roomID string) (online, watching map[string]bool) {
	h.mu.Lock()
	defer h.mu.Unlock()
	online, watching = map[string]bool{}, map[string]bool{}
	r := h.rooms[roomID]
	if r == nil {
		return
	}
	if r.camera != nil {
		online[r.camera.Device.ID] = true
	}
	for id := range r.viewers {
		online[id] = true
	}
	for id := range r.watching {
		watching[id] = true
	}
	return
}
