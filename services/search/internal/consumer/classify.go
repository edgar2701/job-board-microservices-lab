package consumer

import (
	"context"
	"errors"
	"io"
	"net"
	"strings"

	"github.com/jackc/pgx/v5/pgconn"
)

// acquireError marks the deadline of pool.Acquire. It is its own type so that a record deadline, which is a plain
// context.DeadlineExceeded, is never mistaken for an outage.
type acquireError struct {
	err error
}

func (e *acquireError) Error() string {
	return "acquire database connection: " + e.err.Error()
}

func (e *acquireError) Unwrap() error {
	return e.err
}

// AcquireError wraps an error from pool.Acquire so that Classify reports it as an Outage.
func AcquireError(err error) error {
	if err == nil {
		return nil
	}
	return &acquireError{err: err}
}

// Classify returns the failure class of a record error. The order matters: a context error is a
// net.Error too, so context errors are excluded from the net.Error test.
func Classify(err error) Class {
	var ae *acquireError
	if errors.As(err, &ae) {
		return Outage
	}
	var pe *PoisonError
	if errors.As(err, &pe) {
		return Poison
	}
	if isOutage(err) {
		return Outage
	}
	return Record
}

func isOutage(err error) bool {
	var ce *pgconn.ConnectError
	if errors.As(err, &ce) || errors.Is(err, pgconn.ErrConnClosed) ||
		errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF) {
		return true
	}
	var pg *pgconn.PgError
	if errors.As(err, &pg) && outageCode(pg.Code) {
		return true
	}
	return hasNetError(err)
}

// outageCode covers connection exceptions (class 08), admin shutdown and crash shutdown (57P01 to 57P03), and
// too many connections (53300).
func outageCode(code string) bool {
	if strings.HasPrefix(code, "08") {
		return true
	}
	switch code {
	case "57P01", "57P02", "57P03", "53300":
		return true
	}
	return false
}

// hasNetError walks the cause chain and reports a net.Error, skipping the context errors that also satisfy it.
func hasNetError(err error) bool {
	for e := err; e != nil; e = errors.Unwrap(e) {
		if e == context.Canceled || e == context.DeadlineExceeded {
			continue
		}
		if _, ok := e.(net.Error); ok {
			return true
		}
	}
	return false
}
