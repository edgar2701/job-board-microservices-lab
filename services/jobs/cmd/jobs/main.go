// Command jobs serves the Jobs REST API on 127.0.0.1 (hybrid mode).
package main

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"syscall"
	"time"

	"go.opentelemetry.io/contrib/instrumentation/net/http/otelhttp"

	"jobboard/jobs/internal/config"
	"jobboard/jobs/internal/db"
	"jobboard/jobs/internal/httpx"
	"jobboard/jobs/internal/jobs"
	"jobboard/jobs/internal/metrics"
	"jobboard/jobs/internal/outbox"
	"jobboard/jobs/internal/telemetry"
)

const (
	httpShutdownTimeout  = 5 * time.Second
	relayStopTimeout     = 10 * time.Second
	poolCloseTimeout     = 5 * time.Second
	relayBackoffOnFailed = 2 * time.Second
)

// closeWithin runs closeFn and reports whether it returned within d. A close that hangs is abandoned: the caller
// exits anyway (pgxpool.Close blocks until every acquired connection is released).
func closeWithin(closeFn func(), d time.Duration) bool {
	done := make(chan struct{})
	go func() {
		closeFn()
		close(done)
	}()
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-done:
		return true
	case <-t.C:
		return false
	}
}

func main() {
	log := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	if err := run(log); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

func run(log *slog.Logger) error {
	slog.SetDefault(log)
	cfg, err := config.Load(os.Getenv)
	if err != nil {
		return fmt.Errorf("jobs: %w", err)
	}
	pub, err := config.LoadPublicKey(cfg.JWTPublicKeyFile)
	if err != nil {
		return fmt.Errorf("jobs: %w", err)
	}
	if cfg.KafkaBootstrap == "" {
		log.Warn("KAFKA_BOOTSTRAP_SERVERS is not set: the events relay is off")
	}
	// Installed before the pool and the server so that otelpgx and otelhttp pick up the global provider. The flush
	// is deferred, so it runs last, after the server, the relay and the producer have stopped.
	shutdownTelemetry, telErr := telemetry.Setup(context.Background(), "jobs")
	if telErr != nil {
		log.Warn("trace export is off", "error", telErr.Error())
	}
	defer func() { _ = shutdownTelemetry(context.Background()) }()

	startCtx, cancelStart := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancelStart()
	pool, err := db.Open(startCtx, cfg.DatabaseURL)
	if err != nil {
		return fmt.Errorf("jobs: %w", err)
	}
	// Closed at the end of run, unless the relay did not stop in time (then the pool stays open).
	closePool := true
	defer func() {
		if closePool {
			closeWithin(pool.Close, poolCloseTimeout)
		}
	}()
	if err := db.Migrate(startCtx, pool); err != nil {
		return fmt.Errorf("jobs: %w", err)
	}

	var producer outbox.Publisher
	var relay *outbox.Relay
	if cfg.KafkaBootstrap != "" {
		producer, err = outbox.NewKafkaPublisher(cfg.KafkaBootstrap)
		if err != nil {
			return fmt.Errorf("jobs: %w", err)
		}
		relay = outbox.NewRelay(pool, producer, cfg.EventsTopic, relayBackoffOnFailed)
	}

	ln, err := net.Listen("tcp", net.JoinHostPort(cfg.BindAddress, strconv.Itoa(cfg.Port)))
	if err != nil {
		if errors.Is(err, syscall.EADDRINUSE) {
			return fmt.Errorf("jobs: port %d is already in use", cfg.Port)
		}
		return fmt.Errorf("jobs: cannot listen on %s:%d", cfg.BindAddress, cfg.Port)
	}

	m := metrics.New()
	mux := http.NewServeMux()
	mux.Handle("GET /health", httpx.Health(func(ctx context.Context) error { return db.Ping(ctx, pool) }))
	mux.Handle("GET /metrics", m.Handler())
	mux.Handle("/", jobs.Routes(jobs.NewPgStore(pool), pub))

	srv := &http.Server{
		Handler:           otelhttp.NewHandler(httpx.Wrap(m.Middleware(mux), log), "jobs"),
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       60 * time.Second,
	}
	log.Info("listening", "addr", ln.Addr().String())
	if relay != nil {
		relay.Start(context.Background())
		log.Info("events relay started", "topic", cfg.EventsTopic)
	} else {
		log.Warn("events relay not started: KAFKA_BOOTSTRAP_SERVERS is not set")
	}

	errc := make(chan error, 1)
	go func() { errc <- srv.Serve(ln) }()

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	// Shutdown order: HTTP server (5 s), relay (10 s for its in-flight batch), then producer and pool.
	shutdown := func() error {
		httpCtx, cancel := context.WithTimeout(context.Background(), httpShutdownTimeout)
		defer cancel()
		httpErr := srv.Shutdown(httpCtx)
		if relay != nil {
			if !relay.Stop(context.Background(), relayStopTimeout) {
				closePool = false
				return errors.New("jobs: the events relay did not stop within 10 s: producer and pool left open")
			}
			producer.Close()
		}
		return httpErr
	}

	select {
	case err := <-errc:
		_ = shutdown()
		return fmt.Errorf("jobs: server stopped: %w", err)
	case <-ctx.Done():
	}
	return shutdown()
}
