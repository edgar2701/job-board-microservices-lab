package consumer

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgconn"
)

// connectError returns a real *pgconn.ConnectError from a closed local port (no server is involved).
func connectError(t *testing.T) error {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	_, err := pgconn.Connect(ctx, "postgres://u@127.0.0.1:1/d?connect_timeout=1&sslmode=disable")
	var ce *pgconn.ConnectError
	if !errors.As(err, &ce) {
		t.Fatalf("expected a *pgconn.ConnectError from a closed port, got %v (%T)", err, err)
	}
	return err
}

func TestClassifyOutage(t *testing.T) {
	cases := []struct {
		name string
		err  error
	}{
		{"net.OpError", &net.OpError{Op: "dial", Net: "tcp", Err: errors.New("connection refused")}},
		{"io.EOF", io.EOF},
		{"wrapped io.EOF", fmt.Errorf("query: %w", io.EOF)},
		{"io.ErrUnexpectedEOF", io.ErrUnexpectedEOF},
		{"pgconn.ErrConnClosed", pgconn.ErrConnClosed},
		{"ConnectError", connectError(t)},
		{"PgError 08006", &pgconn.PgError{Code: "08006"}},
		{"PgError 08001", &pgconn.PgError{Code: "08001"}},
		{"PgError 57P01", &pgconn.PgError{Code: "57P01"}},
		{"PgError 57P02", &pgconn.PgError{Code: "57P02"}},
		{"PgError 57P03", &pgconn.PgError{Code: "57P03"}},
		{"PgError 53300", &pgconn.PgError{Code: "53300"}},
		{"acquire deadline", AcquireError(context.DeadlineExceeded)},
		{"wrapped acquire deadline", fmt.Errorf("process: %w", AcquireError(context.DeadlineExceeded))},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if got := Classify(tc.err); got != Outage {
				t.Fatalf("Classify(%v) = %v, want Outage", tc.err, got)
			}
		})
	}
}

func TestClassifyRecord(t *testing.T) {
	cases := []struct {
		name string
		err  error
	}{
		{"check violation 23514", &pgconn.PgError{Code: "23514"}},
		{"unique violation 23505", &pgconn.PgError{Code: "23505"}},
		{"plain error", errors.New("plain")},
		{"bare context.DeadlineExceeded", context.DeadlineExceeded},
		{"wrapped bare deadline", fmt.Errorf("process: %w", context.DeadlineExceeded)},
		{"context.Canceled", context.Canceled},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if got := Classify(tc.err); got != Record {
				t.Fatalf("Classify(%v) = %v, want Record", tc.err, got)
			}
		})
	}
}

func TestClassifyPoison(t *testing.T) {
	cases := []struct {
		name string
		err  error
	}{
		{"PoisonError", &PoisonError{Reason: "junk"}},
		{"wrapped PoisonError", fmt.Errorf("process: %w", &PoisonError{Reason: "junk"})},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if got := Classify(tc.err); got != Poison {
				t.Fatalf("Classify(%v) = %v, want Poison", tc.err, got)
			}
		})
	}
}
