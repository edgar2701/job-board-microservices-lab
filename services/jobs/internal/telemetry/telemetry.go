// Package telemetry installs the OpenTelemetry tracer provider and the W3C propagator of the Jobs service.
// Traces go out over OTLP/HTTP when an endpoint is configured; without one, spans still get real trace and span
// ids so the access log and the outbox carry them. Export is asynchronous: a missing or dead collector never
// blocks a request or the startup.
package telemetry

import (
	"context"
	"errors"
	"log/slog"
	"os"
	"time"

	"go.opentelemetry.io/otel"
	"go.opentelemetry.io/otel/attribute"
	"go.opentelemetry.io/otel/exporters/otlp/otlptrace/otlptracehttp"
	"go.opentelemetry.io/otel/propagation"
	sdkresource "go.opentelemetry.io/otel/sdk/resource"
	sdktrace "go.opentelemetry.io/otel/sdk/trace"
)

// shutdownTimeout bounds the final flush; spans that do not leave in time are dropped.
const shutdownTimeout = 3 * time.Second

// Setup installs the global tracer provider and propagator and returns the function that flushes them.
// The returned shutdown is never nil and is bounded to 3 s. A broken exporter configuration returns an error
// after the provider is installed without an exporter, so the caller can log it and carry on.
func Setup(ctx context.Context, serviceName string) (func(context.Context) error, error) {
	otel.SetTextMapPropagator(propagation.TraceContext{})
	otel.SetErrorHandler(otel.ErrorHandlerFunc(func(err error) {
		slog.Warn("telemetry export error", "error", err.Error())
	}))

	res := sdkresource.NewSchemaless(attribute.String("service.name", serviceName))
	opts := []sdktrace.TracerProviderOption{sdktrace.WithResource(res)}

	var setupErr error
	if endpointConfigured() {
		exp, err := otlptracehttp.New(ctx)
		if err != nil {
			setupErr = errors.New("telemetry: OTLP exporter not created, traces are not exported")
		} else {
			opts = append(opts, sdktrace.WithBatcher(exp))
		}
	}
	tp := sdktrace.NewTracerProvider(opts...)
	otel.SetTracerProvider(tp)

	shutdown := func(parent context.Context) error {
		ctx, cancel := context.WithTimeout(context.WithoutCancel(parent), shutdownTimeout)
		defer cancel()
		if err := tp.Shutdown(ctx); err != nil {
			return errors.New("telemetry: span flush did not finish within 3 s")
		}
		return nil
	}
	return shutdown, setupErr
}

// endpointConfigured reports whether an OTLP trace endpoint is set. Without one no exporter is built, so nothing
// is sent to a default localhost address.
func endpointConfigured() bool {
	return os.Getenv("OTEL_EXPORTER_OTLP_ENDPOINT") != "" || os.Getenv("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT") != ""
}
