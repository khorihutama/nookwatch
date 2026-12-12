// Package store keeps rooms, devices, pairing sessions and the audit log in
// SQLite. It is the only package that touches the database.
//
// Secrets never reach the database in clear text: device tokens, pairing
// codes and QR secrets are stored as SHA-256 digests. The audit table is
// append-only, enforced by triggers.
package store

import (
	"context"
	"crypto/rand"
	"database/sql"
	"errors"
	"fmt"
	"math/big"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"github.com/khorihutama/nookwatch/server/internal/token"
	_ "modernc.org/sqlite" // pure-Go driver, no cgo
)

// Role is what a device is allowed to do in its room.
type Role string

const (
	RoleCamera Role = "camera"
	RoleViewer Role = "viewer"
)

// Errors returned by the store. Callers map them to HTTP and WebSocket codes.
var (
	ErrUnauthorized   = errors.New("unauthorized")
	ErrRevoked        = errors.New("session revoked")
	ErrNotFound       = errors.New("not found")
	ErrPairingInvalid = errors.New("pairing code is not valid")
	ErrPairingExpired = errors.New("pairing code expired")
	ErrPairingUsed    = errors.New("pairing code already used")
	ErrBadName        = errors.New("name must be 1 to 40 printable characters")
)

// maxSecretAttempts burns a QR pairing after this many wrong secrets.
const maxSecretAttempts = 5

// Device is a paired camera or viewer.
type Device struct {
	ID         string
	RoomID     string
	Role       Role
	Name       string
	CreatedAt  time.Time
	LastSeenAt time.Time // zero when never seen
	RevokedAt  time.Time // zero while active
}

// Revoked reports whether the device's session was revoked.
func (d Device) Revoked() bool { return !d.RevokedAt.IsZero() }

// Room groups one camera with its viewers.
type Room struct {
	ID   string
	Name string
}

// Pairing is a short-lived, single-use invitation created by a camera.
// Code and Secret are only available right after creation.
type Pairing struct {
	ID        string
	RoomID    string
	Code      string // six digits
	Secret    string // QR secret, 256 bits
	ExpiresAt time.Time
}

// Store wraps the SQLite database.
type Store struct {
	db  *sql.DB
	now func() time.Time
}

// Open opens (and migrates) the database at path. Use ":memory:" in tests.
func Open(path string) (*Store, error) {
	dsn := "file:" + path + "?_pragma=foreign_keys(1)&_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)&_txlock=immediate"
	if path == ":memory:" {
		dsn = "file::memory:?_pragma=foreign_keys(1)&_txlock=immediate"
	}
	db, err := sql.Open("sqlite", dsn)
	if err != nil {
		return nil, fmt.Errorf("open database: %w", err)
	}
	// One connection serialises every statement. The load is small (a home
	// camera and two viewers) and it rules out SQLITE_BUSY races.
	db.SetMaxOpenConns(1)
	s := &Store{db: db, now: time.Now}
	if err := s.migrate(context.Background()); err != nil {
		db.Close()
		return nil, err
	}
	return s, nil
}

// SetClock replaces the time source. Tests use it to move past a TTL.
func (s *Store) SetClock(now func() time.Time) { s.now = now }

// Close closes the database.
func (s *Store) Close() error { return s.db.Close() }

const schema = `
CREATE TABLE IF NOT EXISTS rooms (
	id         TEXT PRIMARY KEY,
	name       TEXT NOT NULL,
	created_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS devices (
	id           TEXT PRIMARY KEY,
	room_id      TEXT NOT NULL REFERENCES rooms(id),
	role         TEXT NOT NULL CHECK (role IN ('camera', 'viewer')),
	name         TEXT NOT NULL,
	token_hash   BLOB NOT NULL,
	created_at   INTEGER NOT NULL,
	last_seen_at INTEGER,
	revoked_at   INTEGER
);
CREATE INDEX IF NOT EXISTS devices_room ON devices(room_id);
CREATE TABLE IF NOT EXISTS pairings (
	id              TEXT PRIMARY KEY,
	room_id         TEXT NOT NULL REFERENCES rooms(id),
	code_hash       BLOB NOT NULL,
	secret_hash     BLOB NOT NULL,
	created_by      TEXT NOT NULL REFERENCES devices(id),
	created_at      INTEGER NOT NULL,
	expires_at      INTEGER NOT NULL,
	used_at         INTEGER,
	failed_attempts INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS pairings_code ON pairings(code_hash);
CREATE TABLE IF NOT EXISTS audit_events (
	id         INTEGER PRIMARY KEY AUTOINCREMENT,
	at         INTEGER NOT NULL,
	room_id    TEXT NOT NULL DEFAULT '',
	device_id  TEXT NOT NULL DEFAULT '',
	event      TEXT NOT NULL,
	detail     TEXT NOT NULL DEFAULT '',
	ip         TEXT NOT NULL DEFAULT '',
	user_agent TEXT NOT NULL DEFAULT ''
);
CREATE INDEX IF NOT EXISTS audit_room ON audit_events(room_id, id);
CREATE TRIGGER IF NOT EXISTS audit_no_update BEFORE UPDATE ON audit_events
BEGIN SELECT RAISE(ABORT, 'audit log is append-only'); END;
CREATE TRIGGER IF NOT EXISTS audit_no_delete BEFORE DELETE ON audit_events
BEGIN SELECT RAISE(ABORT, 'audit log is append-only'); END;
`

func (s *Store) migrate(ctx context.Context) error {
	if _, err := s.db.ExecContext(ctx, schema); err != nil {
		return fmt.Errorf("migrate: %w", err)
	}
	return nil
}

// CleanName trims a user-supplied name and checks it: 1 to 40 characters,
// no control or format characters.
func CleanName(name string) (string, error) {
	name = strings.TrimSpace(name)
	n := utf8.RuneCountInString(name)
	if n == 0 || n > 40 || !utf8.ValidString(name) {
		return "", ErrBadName
	}
	for _, r := range name {
		if unicode.IsControl(r) || unicode.Is(unicode.Cf, r) {
			return "", ErrBadName
		}
	}
	return name, nil
}

func ms(t time.Time) int64 { return t.UnixMilli() }

func fromMS(v sql.NullInt64) time.Time {
	if !v.Valid {
		return time.Time{}
	}
	return time.UnixMilli(v.Int64).UTC()
}

// CreateCamera creates a room with its camera device and returns the camera's token.
func (s *Store) CreateCamera(ctx context.Context, roomName, deviceName string) (Device, string, error) {
	roomName, err := CleanName(roomName)
	if err != nil {
		return Device{}, "", err
	}
	deviceName, err = CleanName(deviceName)
	if err != nil {
		return Device{}, "", err
	}
	now := s.now()
	room := Room{ID: token.NewID("room"), Name: roomName}
	dev := Device{ID: token.NewID("dev"), RoomID: room.ID, Role: RoleCamera, Name: deviceName, CreatedAt: now.UTC()}
	tok, hash := token.Issue(dev.ID)

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return Device{}, "", err
	}
	defer tx.Rollback()
	if _, err := tx.ExecContext(ctx, `INSERT INTO rooms(id, name, created_at) VALUES(?, ?, ?)`, room.ID, room.Name, ms(now)); err != nil {
		return Device{}, "", err
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO devices(id, room_id, role, name, token_hash, created_at) VALUES(?, ?, ?, ?, ?, ?)`,
		dev.ID, dev.RoomID, dev.Role, dev.Name, hash, ms(now)); err != nil {
		return Device{}, "", err
	}
	return dev, tok, tx.Commit()
}

const deviceCols = `id, room_id, role, name, token_hash, created_at, last_seen_at, revoked_at`

type rowScanner interface{ Scan(dest ...any) error }

func scanDevice(r rowScanner) (Device, []byte, error) {
	var d Device
	var hash []byte
	var created int64
	var seen, revoked sql.NullInt64
	err := r.Scan(&d.ID, &d.RoomID, &d.Role, &d.Name, &hash, &created, &seen, &revoked)
	d.CreatedAt = time.UnixMilli(created).UTC()
	d.LastSeenAt = fromMS(seen)
	d.RevokedAt = fromMS(revoked)
	return d, hash, err
}

// Authenticate resolves a bearer token to its device. Revoked devices fail
// with ErrRevoked, every other mismatch with ErrUnauthorized.
func (s *Store) Authenticate(ctx context.Context, tok string) (Device, error) {
	id, secret, ok := token.Parse(tok)
	if !ok {
		return Device{}, ErrUnauthorized
	}
	d, hash, err := scanDevice(s.db.QueryRowContext(ctx, `SELECT `+deviceCols+` FROM devices WHERE id = ?`, id))
	if errors.Is(err, sql.ErrNoRows) {
		// Spend the same hashing work as a real check.
		token.Equal(token.Hash(secret), make([]byte, 32))
		return Device{}, ErrUnauthorized
	}
	if err != nil {
		return Device{}, err
	}
	if !token.Equal(token.Hash(secret), hash) {
		return Device{}, ErrUnauthorized
	}
	if d.Revoked() {
		return Device{}, ErrRevoked
	}
	return d, nil
}

// Room returns a room by id.
func (s *Store) Room(ctx context.Context, id string) (Room, error) {
	var r Room
	err := s.db.QueryRowContext(ctx, `SELECT id, name FROM rooms WHERE id = ?`, id).Scan(&r.ID, &r.Name)
	if errors.Is(err, sql.ErrNoRows) {
		return Room{}, ErrNotFound
	}
	return r, err
}

// Touch records that a device was seen now.
func (s *Store) Touch(ctx context.Context, deviceID string) error {
	_, err := s.db.ExecContext(ctx, `UPDATE devices SET last_seen_at = ? WHERE id = ?`, ms(s.now()), deviceID)
	return err
}

// Devices lists every device in a room, oldest first.
func (s *Store) Devices(ctx context.Context, roomID string) ([]Device, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT `+deviceCols+` FROM devices WHERE room_id = ? ORDER BY created_at, id`, roomID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []Device
	for rows.Next() {
		d, _, err := scanDevice(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, d)
	}
	return out, rows.Err()
}

// Device returns one device of a room. A device of another room is reported
// as ErrNotFound, so ids cannot be probed across rooms.
func (s *Store) Device(ctx context.Context, roomID, deviceID string) (Device, error) {
	d, _, err := scanDevice(s.db.QueryRowContext(ctx, `SELECT `+deviceCols+` FROM devices WHERE id = ? AND room_id = ?`, deviceID, roomID))
	if errors.Is(err, sql.ErrNoRows) {
		return Device{}, ErrNotFound
	}
	return d, err
}

// Revoke marks devices of a room as revoked. Already revoked or unknown ids
// are skipped. It returns the devices that changed.
func (s *Store) Revoke(ctx context.Context, roomID string, ids []string) ([]Device, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	now := s.now()
	var out []Device
	for _, id := range ids {
		res, err := tx.ExecContext(ctx, `UPDATE devices SET revoked_at = ? WHERE id = ? AND room_id = ? AND revoked_at IS NULL`, ms(now), id, roomID)
		if err != nil {
			return nil, err
		}
		if n, _ := res.RowsAffected(); n == 0 {
			continue
		}
		d, _, err := scanDevice(tx.QueryRowContext(ctx, `SELECT `+deviceCols+` FROM devices WHERE id = ?`, id))
		if err != nil {
			return nil, err
		}
		out = append(out, d)
	}
	return out, tx.Commit()
}

func newCode() string {
	n, err := rand.Int(rand.Reader, big.NewInt(1_000_000))
	if err != nil {
		panic("store: crypto/rand failed: " + err.Error())
	}
	return fmt.Sprintf("%06d", n.Int64())
}

// CreatePairing opens a pairing session for the camera's room. Older unused
// pairings of the room are closed, so only the newest QR and code work.
func (s *Store) CreatePairing(ctx context.Context, camera Device, ttl time.Duration) (Pairing, error) {
	if camera.Role != RoleCamera {
		return Pairing{}, ErrUnauthorized
	}
	now := s.now()
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return Pairing{}, err
	}
	defer tx.Rollback()
	if _, err := tx.ExecContext(ctx, `UPDATE pairings SET expires_at = ? WHERE room_id = ? AND used_at IS NULL AND expires_at > ?`,
		ms(now), camera.RoomID, ms(now)); err != nil {
		return Pairing{}, err
	}
	// The code must be unique among live pairings of every room, because a
	// viewer may redeem it without naming the room.
	var code string
	for range 20 {
		c := newCode()
		var taken int
		if err := tx.QueryRowContext(ctx, `SELECT COUNT(*) FROM pairings WHERE code_hash = ? AND used_at IS NULL AND expires_at > ?`,
			token.Hash(c), ms(now)).Scan(&taken); err != nil {
			return Pairing{}, err
		}
		if taken == 0 {
			code = c
			break
		}
	}
	if code == "" {
		return Pairing{}, errors.New("no free pairing code, try again")
	}
	p := Pairing{ID: token.NewID("pair"), RoomID: camera.RoomID, Code: code, Secret: token.Secret(), ExpiresAt: now.Add(ttl).UTC()}
	if _, err := tx.ExecContext(ctx, `INSERT INTO pairings(id, room_id, code_hash, secret_hash, created_by, created_at, expires_at) VALUES(?, ?, ?, ?, ?, ?, ?)`,
		p.ID, p.RoomID, token.Hash(p.Code), token.Hash(p.Secret), camera.ID, ms(now), ms(p.ExpiresAt)); err != nil {
		return Pairing{}, err
	}
	return p, tx.Commit()
}

// Redeemed is the result of a successful pairing.
type Redeemed struct {
	Device Device
	Room   Room
	Token  string
}

type pairingRow struct {
	id, roomID string
	secretHash []byte
	expiresAt  int64
	usedAt     sql.NullInt64
	failed     int
}

// RedeemCode pairs a new viewer with the six-digit fallback code.
func (s *Store) RedeemCode(ctx context.Context, code, viewerName string) (Redeemed, error) {
	name, err := CleanName(viewerName)
	if err != nil {
		return Redeemed{}, err
	}
	if len(code) != 6 || strings.Trim(code, "0123456789") != "" {
		return Redeemed{}, ErrPairingInvalid
	}
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return Redeemed{}, err
	}
	defer tx.Rollback()
	// Newest first: a live code wins over an expired one with the same digits.
	var p pairingRow
	err = tx.QueryRowContext(ctx, `SELECT id, room_id, secret_hash, expires_at, used_at, failed_attempts FROM pairings WHERE code_hash = ? ORDER BY created_at DESC LIMIT 1`,
		token.Hash(code)).Scan(&p.id, &p.roomID, &p.secretHash, &p.expiresAt, &p.usedAt, &p.failed)
	if errors.Is(err, sql.ErrNoRows) {
		return Redeemed{}, ErrPairingInvalid
	}
	if err != nil {
		return Redeemed{}, err
	}
	return s.finishRedeem(ctx, tx, p, name)
}

// RedeemSecret pairs a new viewer with the QR secret of a pairing.
func (s *Store) RedeemSecret(ctx context.Context, pairingID, secret, viewerName string) (Redeemed, error) {
	name, err := CleanName(viewerName)
	if err != nil {
		return Redeemed{}, err
	}
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return Redeemed{}, err
	}
	defer tx.Rollback()
	var p pairingRow
	err = tx.QueryRowContext(ctx, `SELECT id, room_id, secret_hash, expires_at, used_at, failed_attempts FROM pairings WHERE id = ?`,
		pairingID).Scan(&p.id, &p.roomID, &p.secretHash, &p.expiresAt, &p.usedAt, &p.failed)
	if errors.Is(err, sql.ErrNoRows) {
		token.Equal(token.Hash(secret), make([]byte, 32))
		return Redeemed{}, ErrPairingInvalid
	}
	if err != nil {
		return Redeemed{}, err
	}
	if !token.Equal(token.Hash(secret), p.secretHash) {
		// Count the miss and burn the pairing after too many.
		q := `UPDATE pairings SET failed_attempts = failed_attempts + 1 WHERE id = ?`
		if p.failed+1 >= maxSecretAttempts {
			q = `UPDATE pairings SET failed_attempts = failed_attempts + 1, expires_at = MIN(expires_at, ?) WHERE id = ?`
			if _, err := tx.ExecContext(ctx, q, ms(s.now()), p.id); err != nil {
				return Redeemed{}, err
			}
		} else if _, err := tx.ExecContext(ctx, q, p.id); err != nil {
			return Redeemed{}, err
		}
		if err := tx.Commit(); err != nil {
			return Redeemed{}, err
		}
		return Redeemed{Room: Room{ID: p.roomID}}, ErrPairingInvalid
	}
	return s.finishRedeem(ctx, tx, p, name)
}

func (s *Store) finishRedeem(ctx context.Context, tx *sql.Tx, p pairingRow, name string) (Redeemed, error) {
	now := s.now()
	if p.usedAt.Valid {
		return Redeemed{Room: Room{ID: p.roomID}}, ErrPairingUsed
	}
	if p.expiresAt <= ms(now) {
		return Redeemed{Room: Room{ID: p.roomID}}, ErrPairingExpired
	}
	res, err := tx.ExecContext(ctx, `UPDATE pairings SET used_at = ? WHERE id = ? AND used_at IS NULL AND expires_at > ?`, ms(now), p.id, ms(now))
	if err != nil {
		return Redeemed{}, err
	}
	if n, _ := res.RowsAffected(); n != 1 {
		return Redeemed{Room: Room{ID: p.roomID}}, ErrPairingUsed
	}
	var room Room
	if err := tx.QueryRowContext(ctx, `SELECT id, name FROM rooms WHERE id = ?`, p.roomID).Scan(&room.ID, &room.Name); err != nil {
		return Redeemed{}, err
	}
	dev := Device{ID: token.NewID("dev"), RoomID: room.ID, Role: RoleViewer, Name: name, CreatedAt: now.UTC()}
	tok, hash := token.Issue(dev.ID)
	if _, err := tx.ExecContext(ctx, `INSERT INTO devices(id, room_id, role, name, token_hash, created_at) VALUES(?, ?, ?, ?, ?, ?)`,
		dev.ID, dev.RoomID, dev.Role, dev.Name, hash, ms(now)); err != nil {
		return Redeemed{}, err
	}
	if err := tx.Commit(); err != nil {
		return Redeemed{}, err
	}
	return Redeemed{Device: dev, Room: room, Token: tok}, nil
}
