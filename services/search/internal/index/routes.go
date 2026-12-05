package index

import (
	"crypto/rsa"
	"encoding/json"
	"fmt"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"jobboard/search/internal/auth"
	"jobboard/search/internal/httpx"
)

const (
	maxQueryRunes    = 200
	maxLocationRunes = 120
	defaultLimit     = 20
	minLimit         = 1
	maxLimit         = 50
	maxOffset        = 1000
)

// Routes answers GET /?q= behind the bearer token check; both roles may search. Mount it under httpx.Wrap, which
// applies the body cap and the problem+json rewrite of unknown paths.
func Routes(store *Store, key *rsa.PublicKey) http.Handler {
	mux := http.NewServeMux()
	mux.Handle("GET /{$}", auth.Middleware(key)(search(store)))
	return mux
}

type itemJSON struct {
	ID        string    `json:"id"`
	Title     string    `json:"title"`
	Company   string    `json:"company"`
	Location  string    `json:"location"`
	CreatedAt time.Time `json:"created_at"`
	Score     float64   `json:"score"`
}

type pageJSON struct {
	Items  []itemJSON `json:"items"`
	Limit  int        `json:"limit"`
	Offset int        `json:"offset"`
}

func search(store *Store) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		p, ok := parseParams(w, r)
		if !ok {
			return
		}
		hits, err := store.Search(r.Context(), p)
		if err != nil {
			httpx.Problem(w, r, http.StatusServiceUnavailable, "Service Unavailable", "search is temporarily unavailable")
			return
		}
		page := pageJSON{Items: make([]itemJSON, 0, len(hits)), Limit: p.Limit, Offset: p.Offset}
		for _, h := range hits {
			page.Items = append(page.Items, itemJSON{
				ID:        h.ID.String(),
				Title:     h.Title,
				Company:   h.Company,
				Location:  h.Location,
				CreatedAt: h.CreatedAt,
				Score:     h.Score,
			})
		}
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusOK)
		_ = json.NewEncoder(w).Encode(page)
	})
}

// parseParams validates every input before any SQL runs. Messages are fixed strings: input is never echoed.
func parseParams(w http.ResponseWriter, r *http.Request) (Params, bool) {
	q := r.URL.Query()

	query := strings.TrimSpace(q.Get("q"))
	if query == "" || utf8.RuneCountInString(query) > maxQueryRunes || !plainText(query) {
		invalid(w, r, "q", "q must be 1 to 200 characters with no control characters")
		return Params{}, false
	}

	location := strings.TrimSpace(q.Get("location"))
	if location != "" && (utf8.RuneCountInString(location) > maxLocationRunes || !plainText(location)) {
		invalid(w, r, "location", "location must be at most 120 characters with no control characters")
		return Params{}, false
	}

	limit, ok := intParam(w, r, q, "limit", defaultLimit, minLimit, maxLimit)
	if !ok {
		return Params{}, false
	}
	offset, ok := intParam(w, r, q, "offset", 0, 0, maxOffset)
	if !ok {
		return Params{}, false
	}
	return Params{Q: query, Location: location, Limit: limit, Offset: offset}, true
}

func intParam(w http.ResponseWriter, r *http.Request, q url.Values, name string, def, lo, hi int) (int, bool) {
	if !q.Has(name) {
		return def, true
	}
	n, err := strconv.Atoi(q.Get(name))
	if err != nil || n < lo || n > hi {
		invalid(w, r, name, fmt.Sprintf("%s must be an integer from %d to %d", name, lo, hi))
		return 0, false
	}
	return n, true
}

func invalid(w http.ResponseWriter, r *http.Request, field, message string) {
	httpx.Problem(w, r, http.StatusBadRequest, "Bad Request", "invalid query parameters",
		httpx.FieldError{Field: field, Message: message})
}

// plainText reports whether s is valid UTF-8 without any control character (NUL included), the input that
// Postgres would reject with SQLSTATE 22021.
func plainText(s string) bool {
	if !utf8.ValidString(s) {
		return false
	}
	for _, r := range s {
		if unicode.IsControl(r) {
			return false
		}
	}
	return true
}
