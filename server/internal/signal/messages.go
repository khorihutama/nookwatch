// Package signal relays WebRTC signaling between one camera and its viewers.
//
// Every connection authenticates with its device token in the first message.
// After that, each message is checked against the sender's role, its room,
// the target peer and the session state before anything is forwarded.
// Media never passes through this server.
package signal

import (
	"bytes"
	"encoding/json"
	"errors"
	"strings"

	"github.com/khorihutama/nookwatch/server/internal/store"
)

// MaxViewers is the number of viewers that may watch at the same time.
const MaxViewers = 2

// Inbound message types.
const (
	TypeAuth       = "auth"
	TypePing       = "ping"
	TypeWatchStart = "watch_start"
	TypeWatchStop  = "watch_stop"
	TypeOffer      = "offer"
	TypeAnswer     = "answer"
	TypeICE        = "ice_candidate"
	TypeRevoke       = "revoke"
	TypeRevokeAll    = "revoke_all"
	TypeCameraSwitch = "camera_switch"
	TypeCameraFacing = "camera_facing"
)

// Valid values for camera_facing.
const (
	FacingBack  = "back"
	FacingFront = "front"
)

// Outbound-only message types. A client that sends one is refused.
const (
	TypeAuthOK         = "auth_ok"
	TypePong           = "pong"
	TypeError          = "error"
	TypeState          = "state"
	TypeStreamStart    = "stream_start"
	TypeStreamStop     = "stream_stop"
	TypeSessionRevoked = "session_revoked"
	TypeCameraOffline  = "camera_offline"
)

// Error codes sent in {"type":"error","code":...}.
const (
	CodeUnauthorized   = "unauthorized"
	CodeForbidden      = "forbidden"
	CodeBadMessage     = "bad_message"
	CodeRateLimited    = "rate_limited"
	CodeViewerLimit    = "viewer_limit_reached"
	CodeCameraOffline  = "camera_offline"
	CodeNotWatching    = "not_watching"
	CodeUnknownPeer    = "unknown_peer"
	CodeSessionRevoked = "session_revoked"
	CodeNotFound       = "not_found"
	CodeInternal       = "internal"
)

// Candidate mirrors RTCIceCandidateInit.
type Candidate struct {
	Candidate        string  `json:"candidate"`
	SDPMid           *string `json:"sdpMid,omitempty"`
	SDPMLineIndex    *int    `json:"sdpMLineIndex,omitempty"`
	UsernameFragment *string `json:"usernameFragment,omitempty"`
}

// Inbound is every field a client may send. Unknown fields are rejected, so
// a client cannot smuggle extra data (for example TURN credentials) through.
type Inbound struct {
	Type      string     `json:"type"`
	Token     string     `json:"token,omitempty"`
	To        string     `json:"to,omitempty"`
	SDP       string     `json:"sdp,omitempty"`
	Candidate *Candidate `json:"candidate,omitempty"`
	DeviceID  string     `json:"device_id,omitempty"`
	Facing    string     `json:"facing,omitempty"`
}

// State tells peers whether the camera is up and how many viewers watch.
type State struct {
	CameraOnline  bool `json:"camera_online"`
	Watching      int  `json:"watching"`
	Limit         int  `json:"limit"`
	ViewersOnline int  `json:"viewers_online"`
	YouWatching   bool   `json:"you_watching"`
	CameraFacing  string `json:"camera_facing,omitempty"`
}

// DeviceInfo identifies the authenticated device in auth_ok.
type DeviceInfo struct {
	ID     string     `json:"id"`
	Role   store.Role `json:"role"`
	Name   string     `json:"name"`
	RoomID string     `json:"room_id"`
}

// Outbound is every message the server sends.
type Outbound struct {
	Type        string      `json:"type"`
	Code        string      `json:"code,omitempty"`
	Message     string      `json:"message,omitempty"`
	RequestType string      `json:"request_type,omitempty"`
	From        string      `json:"from,omitempty"`
	SDP         string      `json:"sdp,omitempty"`
	Candidate   *Candidate  `json:"candidate,omitempty"`
	ViewerID    string      `json:"viewer_id,omitempty"`
	ViewerName  string      `json:"viewer_name,omitempty"`
	Reason      string      `json:"reason,omitempty"`
	First       bool        `json:"first,omitempty"`
	Last        bool        `json:"last,omitempty"`
	By          string      `json:"by,omitempty"`
	Device      *DeviceInfo `json:"device,omitempty"`
	State       *State      `json:"state,omitempty"`
}

func errMsg(code, reqType, msg string) Outbound {
	return Outbound{Type: TypeError, Code: code, RequestType: reqType, Message: msg}
}

// Limits on relayed payloads.
const (
	maxSDP       = 32 << 10
	maxCandidate = 1024
	maxField     = 256
)

var errBad = errors.New("bad message")

// Decode parses one message strictly: a single JSON object, known fields only.
func Decode(data []byte) (Inbound, error) {
	var m Inbound
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&m); err != nil {
		return Inbound{}, errBad
	}
	if dec.More() {
		return Inbound{}, errBad
	}
	if m.Type == "" || len(m.Type) > 32 || len(m.To) > maxField || len(m.DeviceID) > maxField || len(m.Facing) > 16 {
		return Inbound{}, errBad
	}
	return m, nil
}

// permitted lists, per role, the message types a client may send after auth.
var permitted = map[store.Role]map[string]bool{
	store.RoleCamera: {TypePing: true, TypeOffer: true, TypeICE: true, TypeRevoke: true, TypeRevokeAll: true, TypeCameraFacing: true},
	store.RoleViewer: {TypePing: true, TypeWatchStart: true, TypeWatchStop: true, TypeAnswer: true, TypeICE: true, TypeRevoke: true, TypeRevokeAll: true, TypeCameraSwitch: true},
}

// Authorize decides whether role may send msgType. Server-only types and
// "auth" after the handshake are always refused.
func Authorize(role store.Role, msgType string) bool {
	return permitted[role][msgType]
}

// validate checks the fields each type needs and refuses fields it does not use.
func validate(m Inbound) error {
	if m.Token != "" {
		return errBad
	}
	switch m.Type {
	case TypeOffer, TypeAnswer:
		if m.Candidate != nil || m.DeviceID != "" || m.Facing != "" || len(m.SDP) > maxSDP || !strings.HasPrefix(m.SDP, "v=0") {
			return errBad
		}
	case TypeICE:
		c := m.Candidate
		if c == nil || m.SDP != "" || m.DeviceID != "" || m.Facing != "" || len(c.Candidate) > maxCandidate {
			return errBad
		}
		if c.Candidate != "" && !strings.HasPrefix(c.Candidate, "candidate:") {
			return errBad
		}
		if c.SDPMid != nil && len(*c.SDPMid) > 64 || c.SDPMLineIndex != nil && (*c.SDPMLineIndex < 0 || *c.SDPMLineIndex > 64) ||
			c.UsernameFragment != nil && len(*c.UsernameFragment) > maxField {
			return errBad
		}
	case TypeRevoke:
		if m.DeviceID == "" || m.To != "" || m.SDP != "" || m.Candidate != nil || m.Facing != "" {
			return errBad
		}
	case TypeCameraFacing:
		if (m.Facing != FacingBack && m.Facing != FacingFront) || m.To != "" || m.SDP != "" || m.Candidate != nil || m.DeviceID != "" {
			return errBad
		}
	default:
		if m.To != "" || m.SDP != "" || m.Candidate != nil || m.DeviceID != "" || m.Facing != "" {
			return errBad
		}
	}
	return nil
}
