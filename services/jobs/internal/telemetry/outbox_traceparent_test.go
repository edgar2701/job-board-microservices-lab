//go:build integration

package telemetry_test

import (
	"context"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"regexp"
	"testing"
	"time"

	"github.com/google/uuid"
	"go.opentelemetry.io/contrib/instrumentation/net/http/otelhttp"

	"jobboard/jobs/internal/httpx"
	"jobboard/jobs/internal/outbox"
	"jobboard/jobs/internal/telemetry"
	"jobboard/jobs/internal/testdb"
)

// Without an endpoint the provider still runs: the request span is valid and sampled, so an outbox row written
// inside the request stores a traceparent (it is never silently NULL).
func TestOutboxTraceparentWithoutEndpoint(t *testing.T) {
	clearEndpoints(t)
	shutdown, err := telemetry.Setup(context.Background(), "jobs")
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = shutdown(context.Background()) }()
	pool := testdb.New(t)

	mux := http.NewServeMux()
	mux.HandleFunc("POST /x", func(w http.ResponseWriter, r *http.Request) {
		tx, err := pool.Begin(r.Context())
		if err != nil {
			w.WriteHeader(http.StatusInternalServerError)
			return
		}
		defer func() { _ = tx.Rollback(r.Context()) }()
		if err := outbox.Insert(r.Context(), tx, uuid.New(), "job.created", map[string]string{"k": "v"}, time.Now()); err != nil {
			w.WriteHeader(http.StatusInternalServerError)
			return
		}
		if err := tx.Commit(r.Context()); err != nil {
			w.WriteHeader(http.StatusInternalServerError)
			return
		}
		w.WriteHeader(http.StatusCreated)
	})
	h := otelhttp.NewHandler(httpx.Wrap(mux, slog.New(slog.NewJSONHandler(io.Discard, nil))), "jobs")
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, httptest.NewRequest(http.MethodPost, "/x", nil))
	if rec.Code != http.StatusCreated {
		t.Fatalf("status %d, want 201", rec.Code)
	}

	var tp *string
	if err := pool.QueryRow(context.Background(), "SELECT traceparent FROM outbox ORDER BY seq DESC LIMIT 1").Scan(&tp); err != nil {
		t.Fatal(err)
	}
	if tp == nil {
		t.Fatal("outbox traceparent is NULL without an endpoint")
	}
	if !regexp.MustCompile(`^00-[0-9a-f]{32}-[0-9a-f]{16}-01$`).MatchString(*tp) {
		t.Fatalf("outbox traceparent has an unexpected shape")
	}
}
