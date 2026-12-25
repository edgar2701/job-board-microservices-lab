// Command search serves the Search API on 127.0.0.1 (hybrid mode) or 0.0.0.0 inside its container, and consumes
// jobs.events into the search index.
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
	"strings"
	"syscall"
	"time"

	"github.com/twmb/franz-go/pkg/kgo"
	"go.opentelemetry.io/contrib/instrumentation/net/http/otelhttp"

	"jobboard/search/internal/config"
	"jobboard/search/internal/consumer"
	"jobboard/search/internal/db"
	"jobboard/search/internal/httpx"
	"jobboard/search/internal/index"
	"jobboard/search/internal/telemetry"
)

const (
	httpShutdownTimeout = 3 * time.Second
	// consumerStopTimeout bounds the wait for the consume loop after shutdown starts. The whole shutdown stays
	// under the 10 s budget (3 s here plus at most 3 s of HTTP and 3 s of span flush).
	consumerStopTimeout = 3 * time.Second

	eventsTopic    = "jobs.events"
	eventsDLQTopic = "jobs.events.dlq"
	consumerGroup  = "search.jobs"
)

var errConsumerStopped = errors.New("consumer is not running")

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
		return fmt.Errorf("search: %w", err)
	}
	pub, err := config.LoadPublicKey(cfg.JWTPublicKeyFile)
	if err != nil {
		return fmt.Errorf("search: %w", err)
	}
	// Installed before the pool and the server so that otelpgx and otelhttp pick up the global provider. The flush
	// is deferred, so it runs last, after the server, the consumer and the pool have stopped.
	shutdownTelemetry, telErr := telemetry.Setup(context.Background(), "search")
	if telErr != nil {
		log.Warn("trace export is off", "error", telErr.Error())
	}
	defer func() { _ = shutdownTelemetry(context.Background()) }()

	startCtx, cancelStart := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancelStart()
	pool, err := db.Open(startCtx, cfg.DatabaseURL)
	if err != nil {
		return fmt.Errorf("search: %w", err)
	}
	defer pool.Close()
	if err := db.Migrate(startCtx, pool); err != nil {
		return fmt.Errorf("search: %w", err)
	}

	store := index.NewStore(pool)
	processor := &consumer.Processor{Pool: pool, Store: store}
	cons, err := consumer.New(consumer.RunConfig{
		Brokers:  brokerList(cfg.KafkaBootstrap),
		Topic:    eventsTopic,
		DLQTopic: eventsDLQTopic,
		Group:    consumerGroup,
		Process: func(ctx context.Context, rec *kgo.Record) error {
			return processor.Process(ctx, rec.Key, rec.Value)
		},
	})
	if err != nil {
		return fmt.Errorf("search: %w", err)
	}
	defer cons.Close()

	ln, err := net.Listen("tcp", net.JoinHostPort(cfg.BindAddress, strconv.Itoa(cfg.Port)))
	if err != nil {
		if errors.Is(err, syscall.EADDRINUSE) {
			return fmt.Errorf("search: port %d is already in use", cfg.Port)
		}
		return fmt.Errorf("search: cannot listen on %s:%d", cfg.BindAddress, cfg.Port)
	}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	// The consume loop runs on its own context so that it can be stopped before the HTTP server.
	consCtx, cancelCons := context.WithCancel(context.Background())
	defer cancelCons()
	consumerDone := make(chan error, 1)
	go func() {
		err := cons.Run(consCtx)
		if err != nil {
			log.Error("consumer stopped", "error", err.Error())
		}
		consumerDone <- err
	}()
	stopConsumer := func() {
		cancelCons()
		select {
		case err := <-consumerDone:
			_ = err // already logged by the goroutine above
		case <-time.After(consumerStopTimeout):
			log.Warn("consumer did not stop within the shutdown budget")
		}
	}

	mux := http.NewServeMux()
	mux.Handle("GET /health", httpx.Health(func(ctx context.Context) error {
		if !cons.Alive() {
			return errConsumerStopped
		}
		return db.Ping(ctx, pool)
	}))
	mux.Handle("/", index.Routes(store, pub))

	srv := &http.Server{
		Handler:           otelhttp.NewHandler(httpx.Wrap(mux, log), "search"),
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       60 * time.Second,
	}
	log.Info("listening", "addr", ln.Addr().String())

	errc := make(chan error, 1)
	go func() { errc <- srv.Serve(ln) }()

	shutdown := func() error {
		httpCtx, cancel := context.WithTimeout(context.Background(), httpShutdownTimeout)
		defer cancel()
		return srv.Shutdown(httpCtx)
	}

	select {
	case err := <-errc:
		stopConsumer()
		_ = shutdown()
		return fmt.Errorf("search: server stopped: %w", err)
	case <-ctx.Done():
	}
	stopConsumer()
	return shutdown()
}

// brokerList splits KAFKA_BOOTSTRAP_SERVERS on commas. The value is never logged.
func brokerList(raw string) []string {
	var out []string
	for _, b := range strings.Split(raw, ",") {
		if b = strings.TrimSpace(b); b != "" {
			out = append(out, b)
		}
	}
	return out
}
