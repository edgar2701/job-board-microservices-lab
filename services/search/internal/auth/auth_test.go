package auth

import (
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/golang-jwt/jwt/v5"
	"github.com/google/uuid"
)

const testSub = "7b1f3c2e-4d5a-4e6f-8a9b-0c1d2e3f4a5b"

var (
	keyOnce  sync.Once
	signKey  *rsa.PrivateKey
	otherKey *rsa.PrivateKey
)

func keys(t *testing.T) (*rsa.PrivateKey, *rsa.PrivateKey) {
	t.Helper()
	keyOnce.Do(func() {
		var err error
		if signKey, err = rsa.GenerateKey(rand.Reader, 2048); err != nil {
			panic(err)
		}
		if otherKey, err = rsa.GenerateKey(rand.Reader, 2048); err != nil {
			panic(err)
		}
	})
	return signKey, otherKey
}

func validClaims(now time.Time) jwt.MapClaims {
	return jwt.MapClaims{
		"iss":  "job-board-auth",
		"aud":  "job-board",
		"sub":  testSub,
		"role": "recruiter",
		"iat":  now.Unix(),
		"exp":  now.Add(time.Hour).Unix(),
		"jti":  uuid.NewString(),
	}
}

func signRS256(t *testing.T, key *rsa.PrivateKey, c jwt.MapClaims) string {
	t.Helper()
	s, err := jwt.NewWithClaims(jwt.SigningMethodRS256, c).SignedString(key)
	if err != nil {
		t.Fatal(err)
	}
	return s
}

// protectedHandler records whether the handler ran and which claims it saw.
func protectedHandler(pub *rsa.PublicKey, called *bool, got *Claims) http.Handler {
	return Middleware(pub)(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c, ok := FromContext(r.Context())
		if !ok {
			http.Error(w, "no claims", 500)
			return
		}
		*called = true
		*got = c
		w.WriteHeader(200)
	}))
}

func call(h http.Handler, authorization string) *httptest.ResponseRecorder {
	req := httptest.NewRequest("GET", "/protected", nil)
	if authorization != "" {
		req.Header.Set("Authorization", authorization)
	}
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	return rec
}

func assertProblem401(t *testing.T, name string, rec *httptest.ResponseRecorder) {
	t.Helper()
	if rec.Code != 401 {
		t.Errorf("%s: status %d, want 401", name, rec.Code)
		return
	}
	if ct := rec.Header().Get("Content-Type"); ct != "application/problem+json" {
		t.Errorf("%s: Content-Type %q, want application/problem+json", name, ct)
	}
	if rec.Header().Get("WWW-Authenticate") != "Bearer" {
		t.Errorf("%s: WWW-Authenticate %q, want Bearer", name, rec.Header().Get("WWW-Authenticate"))
	}
	var m map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &m); err != nil || m["status"] != float64(401) {
		t.Errorf("%s: body is not a 401 problem: %q", name, rec.Body.String())
	}
}

func TestTokenVerification(t *testing.T) {
	priv, _ := keys(t)
	pub := &priv.PublicKey
	pubPEM := pem.EncodeToMemory(&pem.Block{Type: "PUBLIC KEY", Bytes: mustPKIX(t, pub)})
	now := time.Now()

	mutate := func(f func(jwt.MapClaims)) jwt.MapClaims {
		c := validClaims(now)
		f(c)
		return c
	}

	type tc struct {
		name       string
		header     string
		wantStatus int
		wantRole   string
	}
	valid := func(c jwt.MapClaims) string { return "Bearer " + signRS256(t, priv, c) }

	cases := []tc{
		{"valid recruiter reaches handler", valid(validClaims(now)), 200, "recruiter"},
		{"valid candidate reaches handler", valid(mutate(func(c jwt.MapClaims) { c["role"] = "candidate" })), 200, "candidate"},
		{"exp 10s ago inside leeway", valid(mutate(func(c jwt.MapClaims) { c["exp"] = now.Add(-10 * time.Second).Unix() })), 200, "recruiter"},
		{"exp 2 min ago", valid(mutate(func(c jwt.MapClaims) { c["exp"] = now.Add(-2 * time.Minute).Unix() })), 401, ""},
		{"nbf one hour ahead", valid(mutate(func(c jwt.MapClaims) { c["nbf"] = now.Add(time.Hour).Unix() })), 401, ""},
		{"missing exp", valid(mutate(func(c jwt.MapClaims) { delete(c, "exp") })), 401, ""},
		{"wrong iss", valid(mutate(func(c jwt.MapClaims) { c["iss"] = "someone-else" })), 401, ""},
		{"wrong aud", valid(mutate(func(c jwt.MapClaims) { c["aud"] = "other-api" })), 401, ""},
		{"signed by another key", "Bearer " + signRS256(t, wrongKey(t), validClaims(now)), 401, ""},
		{"alg none", "Bearer " + unsignedNone(t, validClaims(now)), 401, ""},
		{"HS256 keyed with the public key", "Bearer " + hs256(t, pubPEM, validClaims(now)), 401, ""},
		{"uppercase sub", valid(mutate(func(c jwt.MapClaims) { c["sub"] = strings.ToUpper(testSub) })), 401, ""},
		{"lenient 1-1-1-1-1 sub", valid(mutate(func(c jwt.MapClaims) { c["sub"] = "1-1-1-1-1" })), 401, ""},
		{"non uuid sub", valid(mutate(func(c jwt.MapClaims) { c["sub"] = "not-a-uuid" })), 401, ""},
		{"missing sub", valid(mutate(func(c jwt.MapClaims) { delete(c, "sub") })), 401, ""},
		{"missing role", valid(mutate(func(c jwt.MapClaims) { delete(c, "role") })), 401, ""},
		{"role admin", valid(mutate(func(c jwt.MapClaims) { c["role"] = "admin" })), 401, ""},
		{"role capitalised", valid(mutate(func(c jwt.MapClaims) { c["role"] = "Recruiter" })), 401, ""},
		{"no header", "", 401, ""},
		{"basic scheme", "Basic dXNlcjpwYXNz", 401, ""},
		{"bearer without token", "Bearer ", 401, ""},
		{"garbage token", "Bearer a.b.c", 401, ""},
	}

	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			var called bool
			var got Claims
			h := protectedHandler(pub, &called, &got)
			rec := call(h, c.header)
			if rec.Code != c.wantStatus {
				t.Fatalf("status %d, want %d (body %q)", rec.Code, c.wantStatus, rec.Body.String())
			}
			if c.wantStatus == 200 {
				if !called {
					t.Fatal("handler did not run")
				}
				if got.UserID != uuid.MustParse(testSub) || got.Role != c.wantRole {
					t.Errorf("claims = %+v, want user %s role %s", got, testSub, c.wantRole)
				}
				return
			}
			if called {
				t.Error("handler ran for a rejected token")
			}
			assertProblem401(t, c.name, rec)
			if c.header != "" && strings.Contains(rec.Body.String(), c.header) {
				t.Errorf("401 body echoes the Authorization header")
			}
		})
	}
}

func TestRequireRole(t *testing.T) {
	priv, _ := keys(t)
	now := time.Now()
	reached := 0
	ok := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { reached++; w.WriteHeader(200) })
	h := Middleware(&priv.PublicKey)(RequireRole("recruiter")(ok))

	candidate := validClaims(now)
	candidate["role"] = "candidate"
	rec := call(h, "Bearer "+signRS256(t, priv, candidate))
	if rec.Code != 403 {
		t.Fatalf("candidate on recruiter route: status %d, want 403", rec.Code)
	}
	if ct := rec.Header().Get("Content-Type"); ct != "application/problem+json" {
		t.Errorf("403 Content-Type %q", ct)
	}
	if reached != 0 {
		t.Error("handler ran for a candidate")
	}

	rec = call(h, "Bearer "+signRS256(t, priv, validClaims(now)))
	if rec.Code != 200 || reached != 1 {
		t.Errorf("recruiter: status %d reached %d, want 200 and 1", rec.Code, reached)
	}

	rec = call(h, "")
	if rec.Code != 401 {
		t.Errorf("no token on RequireRole route: status %d, want 401", rec.Code)
	}
}

func wrongKey(t *testing.T) *rsa.PrivateKey {
	_, o := keys(t)
	return o
}

func unsignedNone(t *testing.T, c jwt.MapClaims) string {
	t.Helper()
	s, err := jwt.NewWithClaims(jwt.SigningMethodNone, c).SignedString(jwt.UnsafeAllowNoneSignatureType)
	if err != nil {
		t.Fatal(err)
	}
	return s
}

func hs256(t *testing.T, secret []byte, c jwt.MapClaims) string {
	t.Helper()
	s, err := jwt.NewWithClaims(jwt.SigningMethodHS256, c).SignedString(secret)
	if err != nil {
		t.Fatal(err)
	}
	return s
}

func mustPKIX(t *testing.T, pub *rsa.PublicKey) []byte {
	t.Helper()
	der, err := x509.MarshalPKIXPublicKey(pub)
	if err != nil {
		t.Fatal(err)
	}
	return der
}
