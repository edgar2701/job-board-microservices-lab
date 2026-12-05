//go:build integration

package index

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"jobboard/search/internal/testdb"
)

func TestRoutesRequireToken(t *testing.T) {
	key, other := keysForRoutes(t)
	pool := testdb.New(t)
	h := serverFor(t, NewStore(pool))
	now := time.Now()

	cases := []struct {
		name   string
		token  string
		status int
	}{
		{"no token", "", http.StatusUnauthorized},
		{"expired", signToken(t, key, "candidate", now.Add(-2*time.Minute)), http.StatusUnauthorized},
		{"signed by another key", signToken(t, other, "recruiter", now.Add(time.Hour)), http.StatusUnauthorized},
		{"tampered signature", tamper(signToken(t, key, "candidate", now.Add(time.Hour))), http.StatusUnauthorized},
		{"candidate", signToken(t, key, "candidate", now.Add(time.Hour)), http.StatusOK},
		{"recruiter", signToken(t, key, "recruiter", now.Add(time.Hour)), http.StatusOK},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			rec := get(h, "/?q=x", c.token)
			if rec.Code != c.status {
				t.Fatalf("status %d, want %d (body %q)", rec.Code, c.status, rec.Body.String())
			}
			if c.status == http.StatusUnauthorized {
				if rec.Header().Get("WWW-Authenticate") != "Bearer" {
					t.Fatalf("WWW-Authenticate %q, want Bearer", rec.Header().Get("WWW-Authenticate"))
				}
				assertProblem(t, rec, http.StatusUnauthorized)
				return
			}
			var body struct {
				Items  []json.RawMessage `json:"items"`
				Limit  int               `json:"limit"`
				Offset int               `json:"offset"`
			}
			if err := json.Unmarshal(rec.Body.Bytes(), &body); err != nil {
				t.Fatalf("200 body is not JSON: %v", err)
			}
			if body.Items == nil || body.Limit != 20 || body.Offset != 0 {
				t.Fatalf("200 body = %s, want items array, limit 20, offset 0", rec.Body.String())
			}
		})
	}
}

func TestRoutesBadParameters(t *testing.T) {
	key, _ := keysForRoutes(t)
	pool := testdb.New(t)
	h := serverFor(t, NewStore(pool))
	token := signToken(t, key, "candidate", time.Now().Add(time.Hour))

	long := strings.Repeat("a", 201)
	location := strings.Repeat("b", 121)

	bad := []string{
		"/?q=",
		"/?q=%20%20%20",
		"/?q=" + long,
		"/?q=%00abc",
		"/?q=%FF",
		"/?q=%1F",
		"/?q=x&limit=",
		"/?q=x&limit=0",
		"/?q=x&limit=51",
		"/?q=x&limit=-1",
		"/?q=x&limit=abc",
		"/?q=x&offset=-1",
		"/?q=x&offset=1001",
		"/?q=x&offset=abc",
		"/?q=x&location=" + location,
		"/?q=x&location=%00",
		"/",
	}
	for _, target := range bad {
		rec := get(h, target, token)
		if rec.Code != http.StatusBadRequest {
			t.Errorf("%s: status %d, want 400 (body %q)", target, rec.Code, rec.Body.String())
			continue
		}
		assertProblem(t, rec, http.StatusBadRequest)
	}

	good := []string{
		"/?q=%26%20%7C%20%21%20%3C-%3E",
		"/?q=%22unclosed",
		"/?q=%22",
		"/?q=a%5Cb%5C",
		"/?q=" + strings.Repeat("a", 200),
		"/?q=caf%C3%A9",
		"/?q=%E6%97%A5%E6%9C%AC%E8%AA%9E",
		"/?q=x&limit=1",
		"/?q=x&limit=50",
		"/?q=x&offset=1000",
	}
	for _, target := range good {
		rec := get(h, target, token)
		if rec.Code != http.StatusOK {
			t.Errorf("%s: status %d, want 200 (body %q)", target, rec.Code, rec.Body.String())
		}
	}
}

func TestRoutesBodyOver64KBIs413BeforeAuth(t *testing.T) {
	pool := testdb.New(t)
	h := serverFor(t, NewStore(pool))

	req := httptest.NewRequest(http.MethodPost, "/", strings.NewReader(strings.Repeat("x", 64<<10+1)))
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	assertProblem(t, rec, http.StatusRequestEntityTooLarge)
}
