// Package auth verifies Auth-issued RS256 bearer tokens locally with the shared public key (docs/service-contract.md
// section 3). The keyfunc always returns the RSA public key, so only RS256 can verify.
package auth

import (
	"context"
	"crypto/rsa"
	"net/http"
	"regexp"
	"strings"
	"time"

	"github.com/golang-jwt/jwt/v5"
	"github.com/google/uuid"
	"jobboard/search/internal/httpx"
)

const (
	issuer        = "job-board-auth"
	audience      = "job-board"
	roleCandidate = "candidate"
	roleRecruiter = "recruiter"
)

var canonicalSub = regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`)

// Claims is the verified identity of the caller.
type Claims struct {
	UserID uuid.UUID
	Role   string
}

type ctxKey struct{}

// FromContext returns the claims set by Middleware.
func FromContext(ctx context.Context) (Claims, bool) {
	c, ok := ctx.Value(ctxKey{}).(Claims)
	return c, ok
}

type tokenClaims struct {
	Role string `json:"role"`
	jwt.RegisteredClaims
}

// Middleware rejects every request without a valid bearer token with 401 problem+json.
func Middleware(key *rsa.PublicKey) func(http.Handler) http.Handler {
	parser := jwt.NewParser(
		jwt.WithValidMethods([]string{"RS256"}),
		jwt.WithIssuer(issuer),
		jwt.WithAudience(audience),
		jwt.WithExpirationRequired(),
		jwt.WithLeeway(30*time.Second),
	)
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			claims, ok := verify(parser, key, r.Header.Get("Authorization"))
			if !ok {
				unauthorized(w, r)
				return
			}
			next.ServeHTTP(w, r.WithContext(context.WithValue(r.Context(), ctxKey{}, claims)))
		})
	}
}

// RequireRole answers 403 when the verified caller has another role. It must run after Middleware.
func RequireRole(role string) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			claims, ok := FromContext(r.Context())
			if !ok {
				unauthorized(w, r)
				return
			}
			if claims.Role != role {
				httpx.Problem(w, r, http.StatusForbidden, "Forbidden", "insufficient role for this action")
				return
			}
			next.ServeHTTP(w, r)
		})
	}
}

func verify(parser *jwt.Parser, key *rsa.PublicKey, authorization string) (Claims, bool) {
	scheme, raw, found := strings.Cut(authorization, " ")
	if !found || !strings.EqualFold(scheme, "Bearer") || raw == "" {
		return Claims{}, false
	}
	var tc tokenClaims
	tok, err := parser.ParseWithClaims(raw, &tc, func(*jwt.Token) (any, error) { return key, nil })
	if err != nil || !tok.Valid {
		return Claims{}, false
	}
	if !canonicalSub.MatchString(tc.Subject) {
		return Claims{}, false
	}
	id, err := uuid.Parse(tc.Subject)
	if err != nil {
		return Claims{}, false
	}
	if tc.Role != roleCandidate && tc.Role != roleRecruiter {
		return Claims{}, false
	}
	return Claims{UserID: id, Role: tc.Role}, true
}

func unauthorized(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("WWW-Authenticate", "Bearer")
	httpx.Problem(w, r, http.StatusUnauthorized, "Unauthorized", "a valid bearer token is required")
}
