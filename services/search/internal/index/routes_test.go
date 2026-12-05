package index

import (
	"context"
	"crypto/rand"
	"crypto/rsa"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/golang-jwt/jwt/v5"
	"github.com/google/uuid"

	"jobboard/search/internal/db"
	"jobboard/search/internal/httpx"
)

var (
	routeKeyOnce sync.Once
	routeKey     *rsa.PrivateKey
	routeOther   *rsa.PrivateKey
)

func keysForRoutes(t *testing.T) (*rsa.PrivateKey, *rsa.PrivateKey) {
	t.Helper()
	routeKeyOnce.Do(func() {
		var err error
		if routeKey, err = rsa.GenerateKey(rand.Reader, 2048); err != nil {
			panic(err)
		}
		if routeOther, err = rsa.GenerateKey(rand.Reader, 2048); err != nil {
			panic(err)
		}
	})
	return routeKey, routeOther
}

func signToken(t *testing.T, key *rsa.PrivateKey, role string, exp time.Time) string {
	t.Helper()
	claims := jwt.MapClaims{
		"iss":  "job-board-auth",
		"aud":  "job-board",
		"sub":  uuid.NewString(),
		"role": role,
		"iat":  time.Now().Unix(),
		"exp":  exp.Unix(),
		"jti":  uuid.NewString(),
	}
	s, err := jwt.NewWithClaims(jwt.SigningMethodRS256, claims).SignedString(key)
	if err != nil {
		t.Fatal(err)
	}
	return s
}

// serverFor builds the handler the way main does: the request wrapper around the routes.
func serverFor(t *testing.T, store *Store) http.Handler {
	t.Helper()
	key, _ := keysForRoutes(t)
	return httpx.Wrap(Routes(store, &key.PublicKey), slog.New(slog.NewJSONHandler(io.Discard, nil)))
}

func get(h http.Handler, target, token string) *httptest.ResponseRecorder {
	req := httptest.NewRequest(http.MethodGet, target, nil)
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	return rec
}

func assertProblem(t *testing.T, rec *httptest.ResponseRecorder, status int) {
	t.Helper()
	if rec.Code != status {
		t.Fatalf("status %d, want %d (body %q)", rec.Code, status, rec.Body.String())
	}
	if ct := rec.Header().Get("Content-Type"); ct != "application/problem+json" {
		t.Fatalf("Content-Type %q, want application/problem+json", ct)
	}
	body := rec.Body.String()
	for _, leak := range []string{"SELECT", "websearch", "tsquery", "search_jobs", "pgx", "goroutine"} {
		if strings.Contains(body, leak) {
			t.Fatalf("problem body leaks %q: %s", leak, body)
		}
	}
}

// tamper changes one character of the signature part so the RS256 check fails.
func tamper(token string) string {
	i := strings.LastIndex(token, ".")
	sig := []byte(token[i+1:])
	if sig[0] == 'A' {
		sig[0] = 'B'
	} else {
		sig[0] = 'A'
	}
	return token[:i+1] + string(sig)
}

func TestRoutesDatabaseDownIs503(t *testing.T) {
	key, _ := keysForRoutes(t)
	pool, err := db.Open(context.Background(), "postgres://search_svc:unused@127.0.0.1:1/search?sslmode=disable&connect_timeout=1")
	if err != nil {
		t.Fatal(err)
	}
	defer pool.Close()
	h := serverFor(t, NewStore(pool))

	rec := get(h, "/?q=x", signToken(t, key, "candidate", time.Now().Add(time.Hour)))
	assertProblem(t, rec, http.StatusServiceUnavailable)
}
