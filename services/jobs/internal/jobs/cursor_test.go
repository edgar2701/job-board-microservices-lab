package jobs

import (
	"encoding/base64"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
)

func TestCursorRoundTrip(t *testing.T) {
	want := Cursor{CreatedAt: time.Date(2026, 11, 25, 10, 0, 0, 123456000, time.UTC), ID: uuid.MustParse("7b1f3c2e-4d5a-4e6f-8a9b-0c1d2e3f4a5b")}
	enc := encodeCursor(want)
	got, err := decodeCursor(enc)
	if err != nil {
		t.Fatalf("decode own cursor: %v", err)
	}
	if !got.CreatedAt.Equal(want.CreatedAt) || got.ID != want.ID {
		t.Fatalf("round trip changed the cursor: %+v", got)
	}
}

func TestDecodeCursorRejectsTampering(t *testing.T) {
	const ts = "2026-11-25T10:00:00Z"
	const id = "7b1f3c2e-4d5a-4e6f-8a9b-0c1d2e3f4a5b"
	raw := func(s string) string { return base64.RawURLEncoding.EncodeToString([]byte(s)) }
	cases := map[string]string{
		"empty":                     "",
		"not base64":                "!!!not-base64!!!",
		"no separator":              raw(ts + id),
		"three parts":               raw(ts + "|" + id + "|x"),
		"bad time":                  raw("yesterday|" + id),
		"non uuid id":               raw(ts + "|not-a-uuid"),
		"uppercase uuid id":         raw(ts + "|" + strings.ToUpper(id)),
		"urn form id":               raw(ts + "|urn:uuid:" + id),
		"braced id":                 raw(ts + "|{" + id + "}"),
		"swapped fields":            raw(id + "|" + ts),
		"trailing junk after id":    raw(ts + "|" + id + " "),
		"cut base64":                encodeCursor(Cursor{CreatedAt: time.Now().UTC(), ID: uuid.New()})[:5],
		"sql fragment in the value": raw("' OR 1=1 --|" + id),
	}
	for name, in := range cases {
		if _, err := decodeCursor(in); err == nil {
			t.Errorf("%s: decodeCursor accepted %q", name, in)
		}
	}
}
