// Package outbox is the transactional outbox of the Jobs service. Insert writes an event inside the caller's
// transaction; Relay publishes pending rows to Kafka in seq order. This package imports neither jobs nor httpx.
package outbox

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"go.opentelemetry.io/otel/trace"
)

// Envelope is the JSON value of an event (docs/service-contract.md section 1).
type Envelope struct {
	ID         string          `json:"id"`
	Type       string          `json:"type"`
	Version    int             `json:"version"`
	OccurredAt time.Time       `json:"occurred_at"`
	TraceID    *string         `json:"trace_id"`
	Data       json.RawMessage `json:"data"`
}

// Insert writes one outbox row in tx. The envelope id is the row id, generated here. The stored traceparent and the
// envelope trace_id come from the span context in ctx; both are NULL when that context is not valid.
func Insert(ctx context.Context, tx pgx.Tx, aggregateID uuid.UUID, typ string, data any, now time.Time) error {
	body, err := json.Marshal(data)
	if err != nil {
		return errors.New("outbox: cannot encode event data")
	}
	id := uuid.New()
	traceID, traceparent := traceFields(ctx)
	payload, err := json.Marshal(Envelope{
		ID:         id.String(),
		Type:       typ,
		Version:    1,
		OccurredAt: now.UTC(),
		TraceID:    traceID,
		Data:       body,
	})
	if err != nil {
		return errors.New("outbox: cannot encode envelope")
	}
	if _, err := tx.Exec(ctx,
		`INSERT INTO outbox (id, aggregate_id, type, payload, traceparent) VALUES ($1, $2, $3, $4, $5)`,
		id, aggregateID, typ, payload, traceparent); err != nil {
		return fmt.Errorf("outbox: insert: %w", err)
	}
	return nil
}

// traceFields returns the trace id and the W3C traceparent (00-<traceid>-<spanid>-<flags>) of the span in ctx.
func traceFields(ctx context.Context) (*string, *string) {
	sc := trace.SpanContextFromContext(ctx)
	if !sc.IsValid() {
		return nil, nil
	}
	tid := sc.TraceID().String()
	tp := fmt.Sprintf("00-%s-%s-%02x", tid, sc.SpanID().String(), byte(sc.TraceFlags()))
	return &tid, &tp
}
