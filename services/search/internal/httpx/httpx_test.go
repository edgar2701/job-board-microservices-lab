package httpx

import (
	"bytes"
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"regexp"
	"strings"
	"testing"

	"go.opentelemetry.io/otel/trace"
)

var discard = slog.New(slog.NewJSONHandler(io.Discard, nil))

func do(h http.Handler, req *http.Request) *httptest.ResponseRecorder {
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	return rec
}

func decodeProblem(t *testing.T, rec *httptest.ResponseRecorder) map[string]any {
	t.Helper()
	if ct := rec.Header().Get("Content-Type"); ct != "application/problem+json" {
		t.Fatalf("Content-Type = %q, want application/problem+json (body %q)", ct, rec.Body.String())
	}
	var m map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &m); err != nil {
		t.Fatalf("body is not JSON: %v (%q)", err, rec.Body.String())
	}
	return m
}

func TestProblemShape(t *testing.T) {
	h := Wrap(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		Problem(w, r, 422, "Unprocessable", "bad thing", FieldError{Field: "title", Message: "too long"})
	}), discard)
	rec := do(h, httptest.NewRequest("GET", "/x", nil))
	if rec.Code != 422 {
		t.Fatalf("status = %d, want 422", rec.Code)
	}
	m := decodeProblem(t, rec)
	if m["type"] != "about:blank" || m["title"] != "Unprocessable" || m["detail"] != "bad thing" || m["status"] != float64(422) {
		t.Errorf("unexpected problem body: %v", m)
	}
	if m["request_id"] == nil || m["request_id"] == "" {
		t.Errorf("request_id missing: %v", m)
	}
	errs, ok := m["errors"].([]any)
	if !ok || len(errs) != 1 {
		t.Fatalf("errors = %v", m["errors"])
	}
	if e := errs[0].(map[string]any); e["field"] != "title" || e["message"] != "too long" {
		t.Errorf("field error = %v", e)
	}
}

var generatedID = regexp.MustCompile(`^[A-Za-z0-9._-]{1,128}$`)

func TestRequestIDReuseAndGenerate(t *testing.T) {
	ok := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(200) })
	h := Wrap(ok, discard)
	cases := []struct {
		name, in string
		reuse    bool
	}{
		{"well formed", "abc.DEF-123_x", true},
		{"128 chars", strings.Repeat("a", 128), true},
		{"129 chars", strings.Repeat("a", 129), false},
		{"space", "bad id", false},
		{"non ascii", "é", false},
		{"absent", "", false},
	}
	for _, c := range cases {
		req := httptest.NewRequest("GET", "/", nil)
		if c.in != "" {
			req.Header.Set("X-Request-Id", c.in)
		}
		got := do(h, req).Header().Get("X-Request-Id")
		if !generatedID.MatchString(got) {
			t.Errorf("%s: echoed id %q is not well formed", c.name, got)
		}
		if c.reuse && got != c.in {
			t.Errorf("%s: id %q not reused, got %q", c.name, c.in, got)
		}
		if !c.reuse && got == c.in && c.in != "" {
			t.Errorf("%s: malformed id %q was echoed", c.name, c.in)
		}
	}
}

func TestRequestIDEchoedOnNotFound(t *testing.T) {
	h := Wrap(http.NewServeMux(), discard)
	req := httptest.NewRequest("GET", "/nope", nil)
	req.Header.Set("X-Request-Id", "rid-404")
	rec := do(h, req)
	if rec.Header().Get("X-Request-Id") != "rid-404" {
		t.Errorf("X-Request-Id on 404 = %q", rec.Header().Get("X-Request-Id"))
	}
}

type payload struct {
	X string `json:"x"`
}

func bodyOfLen(n int) []byte {
	prefix, suffix := `{"x":"`, `"}`
	return []byte(prefix + strings.Repeat("a", n-len(prefix)-len(suffix)) + suffix)
}

func echoDecoder(called *bool) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		*called = true
		var p payload
		if !DecodeJSON(w, r, &p) {
			return
		}
		w.WriteHeader(200)
	})
}

func TestBodyCapDeclaredLength(t *testing.T) {
	var called bool
	h := Wrap(echoDecoder(&called), discard)

	rec := do(h, httptest.NewRequest("POST", "/", bytes.NewReader(bodyOfLen(64<<10))))
	if rec.Code != 200 {
		t.Errorf("exactly 64 KB declared: status %d, want 200", rec.Code)
	}

	called = false
	rec = do(h, httptest.NewRequest("POST", "/", bytes.NewReader(bodyOfLen(64<<10+1))))
	if rec.Code != 413 {
		t.Errorf("64 KB + 1 declared: status %d, want 413", rec.Code)
	}
	if called {
		t.Error("handler ran for a declared body over the cap")
	}
	decodeProblem(t, rec)
	if rec.Header().Get("X-Request-Id") == "" {
		t.Error("413 lacks X-Request-Id")
	}
}

func TestBodyCapChunked(t *testing.T) {
	var called bool
	h := Wrap(echoDecoder(&called), discard)

	req := httptest.NewRequest("POST", "/", io.MultiReader(bytes.NewReader(bodyOfLen(64<<10))))
	req.ContentLength = -1
	if rec := do(h, req); rec.Code != 200 {
		t.Errorf("exactly 64 KB chunked: status %d, want 200", rec.Code)
	}

	req = httptest.NewRequest("POST", "/", io.MultiReader(bytes.NewReader(bodyOfLen(64<<10+1))))
	req.ContentLength = -1
	rec := do(h, req)
	if rec.Code != 413 {
		t.Errorf("64 KB + 1 chunked: status %d, want 413", rec.Code)
	}
	decodeProblem(t, rec)
}

func TestDecodeJSONAnswers(t *testing.T) {
	var called bool
	h := Wrap(echoDecoder(&called), discard)
	cases := map[string]struct {
		body string
		want int
	}{
		"valid":            {`{"x":"a"}`, 200},
		"unknown ignored":  {`{"x":"a","zz":1}`, 200},
		"malformed":        {`{"x":`, 400},
		"empty":            {``, 400},
		"trailing value":   {`{"x":"a"} {}`, 400},
		"wrong type":       {`{"x":1}`, 400},
		"trailing garbage": {`{"x":"a"}]`, 400},
	}
	for name, c := range cases {
		rec := do(h, httptest.NewRequest("POST", "/", strings.NewReader(c.body)))
		if rec.Code != c.want {
			t.Errorf("%s: status %d, want %d", name, rec.Code, c.want)
		}
		if c.want == 400 {
			decodeProblem(t, rec)
		}
	}
}

func TestNotFoundAndMethodNotAllowedAreProblems(t *testing.T) {
	mux := http.NewServeMux()
	mux.Handle("GET /health", http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(200) }))
	h := Wrap(mux, discard)

	rec := do(h, httptest.NewRequest("GET", "/nope", nil))
	if rec.Code != 404 {
		t.Fatalf("unknown path: status %d, want 404", rec.Code)
	}
	decodeProblem(t, rec)
	if strings.Contains(rec.Body.String(), "page not found") {
		t.Error("plain-text 404 body leaked through")
	}

	rec = do(h, httptest.NewRequest("POST", "/health", nil))
	if rec.Code != 405 {
		t.Fatalf("wrong method: status %d, want 405", rec.Code)
	}
	decodeProblem(t, rec)
	if !strings.Contains(rec.Header().Get("Allow"), "GET") {
		t.Errorf("Allow = %q, want it to list GET", rec.Header().Get("Allow"))
	}
}

func TestPanicBecomes500WithoutDetails(t *testing.T) {
	h := Wrap(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		panic("boom SECRETPANIC")
	}), discard)
	rec := do(h, httptest.NewRequest("GET", "/", nil))
	if rec.Code != 500 {
		t.Fatalf("status %d, want 500", rec.Code)
	}
	decodeProblem(t, rec)
	if strings.Contains(rec.Body.String(), "SECRETPANIC") || strings.Contains(rec.Body.String(), "boom") {
		t.Errorf("panic detail in body: %q", rec.Body.String())
	}
}

func TestAccessLogFields(t *testing.T) {
	var buf bytes.Buffer
	log := slog.New(slog.NewJSONHandler(&buf, nil))
	h := Wrap(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(201) }), log)

	req := httptest.NewRequest("POST", "/jobs?token=QUERYSECRET", strings.NewReader(`{"title":"BODYSECRET"}`))
	req.Header.Set("Authorization", "Bearer HEADERSECRET")
	req.Header.Set("X-Request-Id", "req-1")
	sc := trace.NewSpanContext(trace.SpanContextConfig{
		TraceID:    trace.TraceID{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16},
		SpanID:     trace.SpanID{1, 2, 3, 4, 5, 6, 7, 8},
		TraceFlags: trace.FlagsSampled,
	})
	req = req.WithContext(trace.ContextWithSpanContext(req.Context(), sc))
	do(h, req)

	lines := strings.Split(strings.TrimSpace(buf.String()), "\n")
	if len(lines) != 1 {
		t.Fatalf("want exactly one log line, got %d: %q", len(lines), buf.String())
	}
	var m map[string]any
	if err := json.Unmarshal([]byte(lines[0]), &m); err != nil {
		t.Fatalf("log line is not JSON: %v", err)
	}
	want := map[string]any{
		"trace_id":   sc.TraceID().String(),
		"span_id":    sc.SpanID().String(),
		"request_id": "req-1",
		"method":     "POST",
		"path":       "/jobs",
		"status":     float64(201),
	}
	for k, v := range want {
		if m[k] != v {
			t.Errorf("log %s = %v, want %v", k, m[k], v)
		}
	}
	if _, ok := m["duration_ms"].(float64); !ok {
		t.Errorf("duration_ms missing or not a number: %v", m["duration_ms"])
	}
	for _, secret := range []string{"QUERYSECRET", "HEADERSECRET", "BODYSECRET"} {
		if strings.Contains(lines[0], secret) {
			t.Errorf("log leaks %s", secret)
		}
	}
}
