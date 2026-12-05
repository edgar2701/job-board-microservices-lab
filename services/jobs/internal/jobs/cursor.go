package jobs

import (
	"encoding/base64"
	"errors"
	"strings"
	"time"

	"github.com/google/uuid"
)

// Cursor marks the last row of a page: rows strictly after (created_at, id) in the list order follow it.
type Cursor struct {
	CreatedAt time.Time
	ID        uuid.UUID
}

var errBadCursor = errors.New("malformed cursor")

// encodeCursor returns the opaque form: base64url of "<created_at RFC3339Nano>|<id>".
func encodeCursor(c Cursor) string {
	raw := c.CreatedAt.UTC().Format(time.RFC3339Nano) + "|" + c.ID.String()
	return base64.RawURLEncoding.EncodeToString([]byte(raw))
}

// decodeCursor accepts only what encodeCursor produces: the id must be a canonical UUID.
func decodeCursor(s string) (Cursor, error) {
	b, err := base64.RawURLEncoding.Strict().DecodeString(s)
	if err != nil {
		return Cursor{}, errBadCursor
	}
	ts, rest, ok := strings.Cut(string(b), "|")
	if !ok {
		return Cursor{}, errBadCursor
	}
	at, err := time.Parse(time.RFC3339Nano, ts)
	if err != nil {
		return Cursor{}, errBadCursor
	}
	id, err := uuid.Parse(rest)
	if err != nil || id.String() != rest {
		return Cursor{}, errBadCursor
	}
	return Cursor{CreatedAt: at, ID: id}, nil
}
