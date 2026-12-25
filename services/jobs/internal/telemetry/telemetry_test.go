package telemetry_test

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"go.opentelemetry.io/contrib/instrumentation/net/http/otelhttp"
	"go.opentelemetry.io/otel"

	"jobboard/jobs/internal/httpx"
	"jobboard/jobs/internal/telemetry"
)

func clearEndpoints(t *testing.T) {
	t.Helper()
	t.Setenv("OTEL_EXPORTER_OTLP_ENDPOINT", "")
	t.Setenv("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT", "")
}

func TestSetupWithoutEndpointDoesNotFail(t *testing.T) {
	clearEndpoints(t)
	shutdown, err := telemetry.Setup(context.Background(), "jobs")
	if err != nil {
		t.Fatalf("Setup without an endpoint returned %v, want nil", err)
	}
	start := time.Now()
	if err := shutdown(context.Background()); err != nil {
		t.Fatalf("shutdown without an exporter returned %v", err)
	}
	if d := time.Since(start); d > time.Second {
		t.Fatalf("shutdown without an exporter took %v", d)
	}
}

func TestShutdownIsBoundedWhenCollectorHangs(t *testing.T) {
	// A collector that accepts connections and never answers: every export waits until the bound cuts it off.
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = ln.Close() }()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func(c net.Conn) { _, _ = io.Copy(io.Discard, c); _ = c.Close() }(c)
		}
	}()
	t.Setenv("OTEL_EXPORTER_OTLP_ENDPOINT", "http://"+ln.Addr().String())
	t.Setenv("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT", "")

	shutdown, err := telemetry.Setup(context.Background(), "jobs")
	if err != nil {
		t.Fatalf("Setup with a hanging collector returned %v", err)
	}
	_, span := otel.Tracer("telemetry-test").Start(context.Background(), "queued")
	span.End()

	start := time.Now()
	_ = shutdown(context.Background())
	if d := time.Since(start); d > 4500*time.Millisecond {
		t.Fatalf("shutdown waited %v with a hanging collector, want about 3 s", d)
	}
}

func TestAccessLogCarriesIncomingTraceID(t *testing.T) {
	clearEndpoints(t)
	shutdown, err := telemetry.Setup(context.Background(), "jobs")
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = shutdown(context.Background()) }()

	var logs bytes.Buffer
	log := slog.New(slog.NewJSONHandler(&logs, nil))
	mux := http.NewServeMux()
	mux.HandleFunc("GET /x", func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusOK) })
	h := otelhttp.NewHandler(httpx.Wrap(mux, log), "jobs")

	const incoming = "4bf92f3577b34da6a3ce929d0e0e4736"
	req := httptest.NewRequest(http.MethodGet, "/x", nil)
	req.Header.Set("Traceparent", "00-"+incoming+"-00f067aa0ba902b7-01")
	h.ServeHTTP(httptest.NewRecorder(), req)

	lines := strings.Split(strings.TrimSpace(logs.String()), "\n")
	var entry map[string]any
	if err := json.Unmarshal([]byte(lines[len(lines)-1]), &entry); err != nil {
		t.Fatalf("access log line is not JSON: %v", err)
	}
	if got := entry["trace_id"]; got != incoming {
		t.Fatalf("access log trace_id = %v, want the incoming %s", got, incoming)
	}
}
