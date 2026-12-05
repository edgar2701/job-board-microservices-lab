package jobs

import (
	"crypto/rsa"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"net/url"
	"strconv"

	"github.com/google/uuid"

	"jobboard/jobs/internal/auth"
	"jobboard/jobs/internal/httpx"
)

const (
	defaultLimit = 20
	maxLimit     = 100
)

// Routes serves the job endpoints. Authentication is applied per route, so an unknown path is a 404 before any
// token check, and a wrong method is a 405 with Allow. key verifies the bearer tokens.
func Routes(store Store, key *rsa.PublicKey) http.Handler {
	h := &handlers{store: store}
	verify := auth.Middleware(key)
	recruiter := auth.RequireRole("recruiter")
	mux := http.NewServeMux()
	mux.Handle("POST /{$}", verify(recruiter(http.HandlerFunc(h.create))))
	mux.Handle("GET /{$}", verify(http.HandlerFunc(h.list)))
	mux.Handle("GET /{id}", verify(http.HandlerFunc(h.get)))
	mux.Handle("POST /{id}/close", verify(recruiter(http.HandlerFunc(h.close))))
	return mux
}

type handlers struct {
	store Store
}

type listResponse struct {
	Items      []Job   `json:"items"`
	NextCursor *string `json:"next_cursor"`
}

func (h *handlers) create(w http.ResponseWriter, r *http.Request) {
	claims, ok := auth.FromContext(r.Context())
	if !ok {
		httpx.Problem(w, r, http.StatusUnauthorized, "Unauthorized", "a valid bearer token is required")
		return
	}
	var in CreateInput
	if !httpx.DecodeJSON(w, r, &in) {
		return
	}
	in = in.Trimmed()
	if errs := Validate(in); len(errs) > 0 {
		httpx.Problem(w, r, http.StatusBadRequest, "Validation failed", "one or more fields are invalid", errs...)
		return
	}
	j, err := h.store.Create(r.Context(), claims.UserID, in)
	if err != nil {
		storeFailed(w, r, "create", err)
		return
	}
	writeJSON(w, http.StatusCreated, j)
}

func (h *handlers) list(w http.ResponseWriter, r *http.Request) {
	// url.Query would silently drop a pair with a bad escape, turning a tampered cursor into a first-page request.
	q, err := url.ParseQuery(r.URL.RawQuery)
	if err != nil {
		httpx.Problem(w, r, http.StatusBadRequest, "Bad Request", "query string is malformed")
		return
	}
	limit := defaultLimit
	if q.Has("limit") {
		n, err := strconv.Atoi(q.Get("limit"))
		if err != nil || n < 1 || n > maxLimit {
			httpx.Problem(w, r, http.StatusBadRequest, "Bad Request", "limit must be an integer from 1 to 100")
			return
		}
		limit = n
	}
	var cursor *Cursor
	if q.Has("cursor") {
		c, err := decodeCursor(q.Get("cursor"))
		if err != nil {
			httpx.Problem(w, r, http.StatusBadRequest, "Bad Request", "cursor is malformed")
			return
		}
		cursor = &c
	}
	items, next, err := h.store.ListOpen(r.Context(), limit, cursor)
	if err != nil {
		storeFailed(w, r, "list", err)
		return
	}
	if items == nil {
		items = []Job{}
	}
	resp := listResponse{Items: items}
	if next != nil {
		s := encodeCursor(*next)
		resp.NextCursor = &s
	}
	writeJSON(w, http.StatusOK, resp)
}

func (h *handlers) get(w http.ResponseWriter, r *http.Request) {
	id, ok := pathID(w, r)
	if !ok {
		return
	}
	j, err := h.store.Get(r.Context(), id)
	if err != nil {
		storeFailed(w, r, "get", err)
		return
	}
	writeJSON(w, http.StatusOK, j)
}

func (h *handlers) close(w http.ResponseWriter, r *http.Request) {
	claims, ok := auth.FromContext(r.Context())
	if !ok {
		httpx.Problem(w, r, http.StatusUnauthorized, "Unauthorized", "a valid bearer token is required")
		return
	}
	id, ok := pathID(w, r)
	if !ok {
		return
	}
	j, err := h.store.Close(r.Context(), id, claims.UserID)
	if err != nil {
		storeFailed(w, r, "close", err)
		return
	}
	writeJSON(w, http.StatusOK, j)
}

// pathID parses {id} as a canonical UUID; anything else is 400.
func pathID(w http.ResponseWriter, r *http.Request) (uuid.UUID, bool) {
	raw := r.PathValue("id")
	id, err := uuid.Parse(raw)
	if err != nil || id.String() != raw {
		httpx.Problem(w, r, http.StatusBadRequest, "Bad Request", "id must be a canonical UUID")
		return uuid.Nil, false
	}
	return id, true
}

// storeFailed maps store errors to problems. Unexpected errors are logged without their text and answered 500.
func storeFailed(w http.ResponseWriter, r *http.Request, op string, err error) {
	switch {
	case errors.Is(err, ErrNotFound):
		httpx.Problem(w, r, http.StatusNotFound, "Not Found", "job not found")
	case errors.Is(err, ErrForbidden):
		httpx.Problem(w, r, http.StatusForbidden, "Forbidden", "only the owner can close this job")
	default:
		slog.ErrorContext(r.Context(), "jobs store error", "op", op, "error_type", fmt.Sprintf("%T", err))
		httpx.Problem(w, r, http.StatusInternalServerError, "Internal Server Error", "unexpected error")
	}
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}
