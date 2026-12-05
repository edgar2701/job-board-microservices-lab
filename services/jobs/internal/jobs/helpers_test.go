//go:build integration

package jobs

import (
	"context"
	"crypto/rand"
	"crypto/rsa"
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/golang-jwt/jwt/v5"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"

	"jobboard/jobs/internal/httpx"
	"jobboard/jobs/internal/testdb"
)

func TestMain(m *testing.M) {
	code := m.Run()
	testdb.Stop()
	os.Exit(code)
}

var (
	keyOnce sync.Once
	signKey *rsa.PrivateKey
)

func privateKey(t *testing.T) *rsa.PrivateKey {
	t.Helper()
	keyOnce.Do(func() {
		k, err := rsa.GenerateKey(rand.Reader, 2048)
		if err != nil {
			panic(err)
		}
		signKey = k
	})
	return signKey
}

var (
	recruiterID = uuid.MustParse("11111111-2222-4333-8444-555555555555")
	otherRecID  = uuid.MustParse("66666666-7777-4888-8999-aaaaaaaaaaaa")
	candidateID = uuid.MustParse("bbbbbbbb-cccc-4ddd-8eee-ffffffffffff")
)

// token signs an RS256 token the way Auth does; role and sub are the only claims that matter here.
func token(t *testing.T, sub uuid.UUID, role string) string {
	t.Helper()
	now := time.Now()
	c := jwt.MapClaims{
		"iss":  "job-board-auth",
		"aud":  "job-board",
		"sub":  sub.String(),
		"role": role,
		"iat":  now.Unix(),
		"exp":  now.Add(time.Hour).Unix(),
		"jti":  uuid.NewString(),
	}
	s, err := jwt.NewWithClaims(jwt.SigningMethodRS256, c).SignedString(privateKey(t))
	if err != nil {
		t.Fatal(err)
	}
	return s
}

// env is one HTTP surface over a fresh database.
type env struct {
	t    *testing.T
	pool *pgxpool.Pool
	h    http.Handler
}

func newEnv(t *testing.T) *env {
	t.Helper()
	pool := testdb.New(t)
	log := slog.New(slog.NewJSONHandler(io.Discard, nil))
	h := httpx.Wrap(Routes(NewPgStore(pool), &privateKey(t).PublicKey), log)
	return &env{t: t, pool: pool, h: h}
}

func (e *env) do(method, path, bearer, body string) *httptest.ResponseRecorder {
	e.t.Helper()
	var req *http.Request
	if body != "" {
		req = httptest.NewRequest(method, path, strings.NewReader(body))
		req.Header.Set("Content-Type", "application/json")
	} else {
		req = httptest.NewRequest(method, path, nil)
	}
	if bearer != "" {
		req.Header.Set("Authorization", "Bearer "+bearer)
	}
	rec := httptest.NewRecorder()
	e.h.ServeHTTP(rec, req)
	return rec
}

func (e *env) asRecruiter(method, path, body string) *httptest.ResponseRecorder {
	return e.do(method, path, token(e.t, recruiterID, "recruiter"), body)
}

func (e *env) asCandidate(method, path, body string) *httptest.ResponseRecorder {
	return e.do(method, path, token(e.t, candidateID, "candidate"), body)
}

func (e *env) create(title string) Job {
	e.t.Helper()
	body := `{"title":"` + title + `","description":"d","company":"c","location":"l"}`
	rec := e.asRecruiter("POST", "/", body)
	if rec.Code != http.StatusCreated {
		e.t.Fatalf("create: status %d body %s", rec.Code, rec.Body.String())
	}
	var j Job
	mustJSON(e.t, rec, &j)
	return j
}

func (e *env) count(q string, args ...any) int {
	e.t.Helper()
	var n int
	if err := e.pool.QueryRow(context.Background(), q, args...).Scan(&n); err != nil {
		e.t.Fatal(err)
	}
	return n
}

func mustJSON(t *testing.T, rec *httptest.ResponseRecorder, v any) {
	t.Helper()
	if err := json.Unmarshal(rec.Body.Bytes(), v); err != nil {
		t.Fatalf("decode %q: %v", rec.Body.String(), err)
	}
}

func assertProblem(t *testing.T, rec *httptest.ResponseRecorder, status int) {
	t.Helper()
	if rec.Code != status {
		t.Fatalf("status %d, want %d (body %s)", rec.Code, status, rec.Body.String())
	}
	if ct := rec.Header().Get("Content-Type"); ct != "application/problem+json" {
		t.Fatalf("Content-Type %q, want application/problem+json", ct)
	}
	if strings.Contains(rec.Body.String(), "goroutine") || strings.Contains(rec.Body.String(), "panic") {
		t.Fatalf("problem body leaks internals: %s", rec.Body.String())
	}
}
