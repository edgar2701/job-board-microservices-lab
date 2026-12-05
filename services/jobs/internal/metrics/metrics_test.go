package metrics

import (
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"testing"
)

// newChain mirrors the real wiring in cmd/jobs: the middleware sits outside an outer mux whose catch-all hands
// the request to an inner mux (jobs.Routes), with /health and /metrics on the outer mux.
func newChain(t *testing.T) (*Metrics, http.Handler) {
	t.Helper()
	m := New()
	inner := http.NewServeMux()
	ok := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusOK) })
	inner.Handle("GET /{id}", ok)
	inner.Handle("POST /{$}", ok)
	outer := http.NewServeMux()
	outer.Handle("GET /health", ok)
	outer.Handle("GET /metrics", m.Handler())
	outer.Handle("/", inner)
	return m, m.Middleware(outer)
}

func serve(h http.Handler, method, target string) *httptest.ResponseRecorder {
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, httptest.NewRequest(method, target, nil))
	return rec
}

func scrape(m *Metrics) string {
	return serve(m.Handler(), "GET", "/metrics").Body.String()
}

// seriesLines returns the exposition lines that start with prefix.
func seriesLines(body, prefix string) []string {
	var out []string
	for _, line := range strings.Split(body, "\n") {
		if strings.HasPrefix(line, prefix) {
			out = append(out, line)
		}
	}
	return out
}

func TestHandlerExposesRequestCounter(t *testing.T) {
	m, h := newChain(t)
	serve(h, "GET", "/a1")
	body := scrape(m)
	want := `http_server_requests_total{method="GET",route="GET /{id}",status="200"} 1`
	if !strings.Contains(body, want+"\n") {
		t.Errorf("exposition lacks %q; counter lines: %q", want, seriesLines(body, "http_server_requests_total{"))
	}
}

func TestHandlerContentTypeIsPrometheusText(t *testing.T) {
	m, _ := newChain(t)
	rec := serve(m.Handler(), "GET", "/metrics")
	if ct := rec.Header().Get("Content-Type"); !strings.HasPrefix(ct, "text/plain") {
		t.Errorf("Content-Type = %q, want text/plain", ct)
	}
	if !strings.Contains(rec.Body.String(), "go_goroutines") {
		t.Errorf("exposition lacks go_goroutines")
	}
}

func TestRouteLabelIsTheTemplateNotThePath(t *testing.T) {
	m, h := newChain(t)
	serve(h, "GET", "/a1")
	serve(h, "GET", "/b2")
	serve(h, "GET", "/c3")
	lines := seriesLines(scrape(m), "http_server_requests_total{")
	if len(lines) != 1 {
		t.Fatalf("got %d request series, want 1: %q", len(lines), lines)
	}
	if !strings.Contains(lines[0], `route="GET /{id}"`) || !strings.HasSuffix(lines[0], " 3") {
		t.Errorf("series %q, want route template with count 3", lines[0])
	}
	if strings.Contains(scrape(m), "/a1") {
		t.Errorf("a raw path leaked into the exposition")
	}
}

func TestUnmatchedRoutesShareOneLabel(t *testing.T) {
	m, h := newChain(t)
	for i := 0; i < 50; i++ {
		serve(h, "GET", "/junk-"+strconv.Itoa(i)+"/secret-token-"+strconv.Itoa(i*7))
	}
	body := scrape(m)
	lines := seriesLines(body, "http_server_requests_total{")
	if len(lines) != 1 {
		t.Fatalf("got %d request series, want 1 (UNMATCHED): %q", len(lines), lines)
	}
	if !strings.Contains(lines[0], `route="UNMATCHED"`) || !strings.HasSuffix(lines[0], " 50") {
		t.Errorf("series %q, want route UNMATCHED with count 50", lines[0])
	}
	if strings.Contains(body, "junk-") || strings.Contains(body, "secret-token") {
		t.Errorf("a raw junk path leaked into the exposition")
	}
}

func TestUnknownMethodsShareOneLabel(t *testing.T) {
	m, h := newChain(t)
	for _, method := range []string{"FOO1", "BAR2", "BAZ3"} {
		serve(h, method, "/a1")
	}
	body := scrape(m)
	for _, line := range seriesLines(body, "http_server_requests_total{") {
		if strings.Contains(line, "FOO1") || strings.Contains(line, "BAR2") || strings.Contains(line, "BAZ3") {
			t.Errorf("client-chosen method leaked into a label: %q", line)
		}
	}
	if n := len(seriesLines(body, "http_server_requests_total{")); n != 1 {
		t.Errorf("got %d request series for three unknown methods, want 1 (OTHER)", n)
	}
}

func TestHealthAndMetricsAreNotCounted(t *testing.T) {
	m, h := newChain(t)
	serve(h, "GET", "/health")
	serve(h, "GET", "/metrics")
	serve(h, "GET", "/metrics")
	body := scrape(m)
	if lines := seriesLines(body, "http_server_requests_total{"); len(lines) != 0 {
		t.Errorf("health or metrics were counted: %q", lines)
	}
	if lines := seriesLines(body, "http_server_request_duration_seconds_count{"); len(lines) != 0 {
		t.Errorf("health or metrics were timed: %q", lines)
	}
}

func TestStatusLabelIsTheWrittenStatus(t *testing.T) {
	m := New()
	notFound := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusNotFound) })
	silent := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {})
	mux := http.NewServeMux()
	mux.Handle("GET /missing/{id}", notFound)
	mux.Handle("GET /silent/{id}", silent)
	h := m.Middleware(mux)
	serve(h, "GET", "/missing/1")
	serve(h, "GET", "/silent/1")
	body := scrape(m)
	if !strings.Contains(body, `status="404"} 1`) {
		t.Errorf("no status 404 series: %q", seriesLines(body, "http_server_requests_total{"))
	}
	if !strings.Contains(body, `route="GET /silent/{id}",status="200"} 1`) {
		t.Errorf("a handler that writes nothing should count as 200: %q", seriesLines(body, "http_server_requests_total{"))
	}
}

func TestDurationHistogramHasBuckets(t *testing.T) {
	m, h := newChain(t)
	serve(h, "GET", "/a1")
	body := scrape(m)
	for _, le := range []string{"0.005", "0.1", "1", "5"} {
		want := `http_server_request_duration_seconds_bucket{method="GET",route="GET /{id}",le="` + le + `"}`
		if !strings.Contains(body, want) {
			t.Errorf("missing bucket %s", want)
		}
	}
	if !strings.Contains(body, `http_server_request_duration_seconds_count{method="GET",route="GET /{id}"} 1`) {
		t.Errorf("histogram count missing or wrong")
	}
}

func TestCreateRouteLabelIsTheExactPattern(t *testing.T) {
	m, h := newChain(t)
	serve(h, "POST", "/")
	body := scrape(m)
	if !strings.Contains(body, `http_server_requests_total{method="POST",route="POST /{$}",status="200"} 1`) {
		t.Errorf("create route label missing: %q", seriesLines(body, "http_server_requests_total{"))
	}
}
