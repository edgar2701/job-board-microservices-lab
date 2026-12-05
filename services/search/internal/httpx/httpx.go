// Package httpx holds the HTTP conventions shared by the routes: problem+json errors, request ids,
// the 64 KB body cap, the JSON access log, panic recovery and the health handler.
package httpx

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"regexp"
	"strings"
	"time"

	"github.com/google/uuid"
	"go.opentelemetry.io/otel/trace"
)

// MaxBodyBytes is the request body cap (declared and streamed).
const MaxBodyBytes = 64 << 10

var requestIDPattern = regexp.MustCompile(`^[A-Za-z0-9._-]{1,128}$`)

type ctxKey struct{}

// FieldError points at one invalid field of a request body.
type FieldError struct {
	Field   string `json:"field"`
	Message string `json:"message"`
}

type problem struct {
	Type      string       `json:"type"`
	Title     string       `json:"title"`
	Status    int          `json:"status"`
	Detail    string       `json:"detail,omitempty"`
	RequestID string       `json:"request_id,omitempty"`
	Errors    []FieldError `json:"errors,omitempty"`
}

// RequestID returns the id of the request, or "" when the context did not pass through Wrap.
func RequestID(ctx context.Context) string {
	v, _ := ctx.Value(ctxKey{}).(string)
	return v
}

// Problem writes an application/problem+json error. Detail and field messages are fixed strings chosen by the
// caller; input is never echoed.
func Problem(w http.ResponseWriter, r *http.Request, status int, title, detail string, errs ...FieldError) {
	p := problem{Type: "about:blank", Title: title, Status: status, Detail: detail, Errors: errs}
	if r != nil {
		p.RequestID = RequestID(r.Context())
	}
	w.Header().Set("Content-Type", "application/problem+json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(p)
}

// DecodeJSON reads exactly one JSON document from the request body into v (unknown fields are ignored).
// It answers 413 when the body cap was hit and 400 otherwise, and returns false once it has answered.
func DecodeJSON(w http.ResponseWriter, r *http.Request, v any) bool {
	dec := json.NewDecoder(r.Body)
	if err := dec.Decode(v); err != nil {
		bodyError(w, r, err)
		return false
	}
	var extra json.RawMessage
	err := dec.Decode(&extra)
	if errors.Is(err, io.EOF) {
		return true
	}
	if err == nil {
		err = errors.New("trailing data after the JSON document")
	}
	bodyError(w, r, err)
	return false
}

func bodyError(w http.ResponseWriter, r *http.Request, err error) {
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) {
		Problem(w, r, http.StatusRequestEntityTooLarge, "Payload Too Large", "request body exceeds 64 KB")
		return
	}
	Problem(w, r, http.StatusBadRequest, "Bad Request", "request body must be a single JSON document")
}

// Wrap applies the request id, the body cap, the JSON access log, panic recovery and the problem+json rewrite
// of the plain-text 404 and 405 that ServeMux produces.
func Wrap(h http.Handler, log *slog.Logger) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		start := time.Now()
		rid := r.Header.Get("X-Request-Id")
		if !requestIDPattern.MatchString(rid) {
			rid = uuid.NewString()
		}
		w.Header().Set("X-Request-Id", rid)
		r = r.WithContext(context.WithValue(r.Context(), ctxKey{}, rid))
		sw := &statusWriter{ResponseWriter: w, req: r}

		defer func() {
			if v := recover(); v != nil {
				log.ErrorContext(r.Context(), "panic", "panic_type", fmt.Sprintf("%T", v))
				if !sw.wrote {
					Problem(sw, r, http.StatusInternalServerError, "Internal Server Error", "unexpected error")
				}
			}
			logAccess(log, r, sw.status(), time.Since(start))
		}()

		if r.ContentLength > MaxBodyBytes {
			Problem(sw, r, http.StatusRequestEntityTooLarge, "Payload Too Large", "request body exceeds 64 KB")
			return
		}
		r.Body = http.MaxBytesReader(w, r.Body, MaxBodyBytes)
		h.ServeHTTP(sw, r)
	})
}

func logAccess(log *slog.Logger, r *http.Request, status int, d time.Duration) {
	sc := trace.SpanContextFromContext(r.Context())
	var traceID, spanID any
	if sc.HasTraceID() {
		traceID = sc.TraceID().String()
	}
	if sc.HasSpanID() {
		spanID = sc.SpanID().String()
	}
	log.LogAttrs(r.Context(), slog.LevelInfo, "request",
		slog.Any("trace_id", traceID),
		slog.Any("span_id", spanID),
		slog.String("request_id", RequestID(r.Context())),
		slog.String("method", r.Method),
		slog.String("path", r.URL.Path),
		slog.Int("status", status),
		slog.Float64("duration_ms", float64(d.Microseconds())/1000),
	)
}

// statusWriter records the status and turns a plain-text 404 or 405 into problem+json (keeping Allow).
type statusWriter struct {
	http.ResponseWriter
	req     *http.Request
	code    int
	wrote   bool
	swallow bool
}

func (s *statusWriter) status() int {
	if s.code == 0 {
		return http.StatusOK
	}
	return s.code
}

func (s *statusWriter) WriteHeader(code int) {
	if s.wrote {
		return
	}
	s.wrote = true
	s.code = code
	h := s.Header()
	if (code == http.StatusNotFound || code == http.StatusMethodNotAllowed) &&
		!strings.HasPrefix(h.Get("Content-Type"), "application/problem+json") {
		h.Del("Content-Type")
		h.Del("Content-Length")
		h.Del("X-Content-Type-Options")
		s.swallow = true
		detail := "no route matches this request"
		if code == http.StatusMethodNotAllowed {
			detail = "method not allowed on this route"
		}
		Problem(s.ResponseWriter, s.req, code, http.StatusText(code), detail)
		return
	}
	s.ResponseWriter.WriteHeader(code)
}

func (s *statusWriter) Write(b []byte) (int, error) {
	if !s.wrote {
		s.WriteHeader(http.StatusOK)
	}
	if s.swallow {
		return len(b), nil
	}
	return s.ResponseWriter.Write(b)
}

// Unwrap lets http.ResponseController reach the underlying writer.
func (s *statusWriter) Unwrap() http.ResponseWriter {
	return s.ResponseWriter
}
