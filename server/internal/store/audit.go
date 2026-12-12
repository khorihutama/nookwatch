package store

import (
	"context"
	"time"
	"unicode/utf8"
)

// Audit event names. Detail text is always built by the server from fixed
// phrases and device names; it never carries tokens, codes, SDP or ICE data.
const (
	EvCameraRegistered   = "camera_registered"
	EvPairingOpened      = "pairing_opened"
	EvPairCreated        = "pair_created"
	EvPairFailed         = "pair_failed"
	EvAuthFailed         = "auth_failed"
	EvCameraConnected    = "camera_connected"
	EvCameraDisconnected = "camera_disconnected"
	EvViewerConnected    = "viewer_connected"
	EvViewerDisconnected = "viewer_disconnected"
	EvStreamStarted      = "stream_started"
	EvStreamStopped      = "stream_stopped"
	EvWatchStarted       = "watch_started"
	EvWatchStopped       = "watch_stopped"
	EvCameraSwitch       = "camera_switch"
	EvViewerLimit        = "viewer_limit_reached"
	EvSessionRevoked     = "session_revoked"
	EvMessageRejected    = "message_rejected"
	EvRateLimited        = "rate_limited"
)

// Event is one audit row.
type Event struct {
	ID        int64     `json:"id"`
	At        time.Time `json:"at"`
	RoomID    string    `json:"-"`
	DeviceID  string    `json:"device_id,omitempty"`
	Event     string    `json:"event"`
	Detail    string    `json:"detail,omitempty"`
	IP        string    `json:"ip,omitempty"`
	UserAgent string    `json:"user_agent,omitempty"`
}

func clip(s string, n int) string {
	if utf8.RuneCountInString(s) <= n {
		return s
	}
	r := []rune(s)
	return string(r[:n])
}

// Append writes an audit event. The table rejects UPDATE and DELETE.
func (s *Store) Append(ctx context.Context, e Event) error {
	if e.At.IsZero() {
		e.At = s.now()
	}
	_, err := s.db.ExecContext(ctx,
		`INSERT INTO audit_events(at, room_id, device_id, event, detail, ip, user_agent) VALUES(?, ?, ?, ?, ?, ?, ?)`,
		ms(e.At), e.RoomID, e.DeviceID, clip(e.Event, 40), clip(e.Detail, 160), clip(e.IP, 64), clip(e.UserAgent, 160))
	return err
}

// Audit returns the newest events of a room, newest first.
func (s *Store) Audit(ctx context.Context, roomID string, limit int) ([]Event, error) {
	if limit <= 0 || limit > 200 {
		limit = 50
	}
	rows, err := s.db.QueryContext(ctx,
		`SELECT id, at, room_id, device_id, event, detail, ip, user_agent FROM audit_events WHERE room_id = ? ORDER BY id DESC LIMIT ?`,
		roomID, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []Event
	for rows.Next() {
		var e Event
		var at int64
		if err := rows.Scan(&e.ID, &at, &e.RoomID, &e.DeviceID, &e.Event, &e.Detail, &e.IP, &e.UserAgent); err != nil {
			return nil, err
		}
		e.At = time.UnixMilli(at).UTC()
		out = append(out, e)
	}
	return out, rows.Err()
}
