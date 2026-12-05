package httpx

import (
	"context"
	"errors"
	"io"
	"net/http"
	"time"
)

const healthBudget = 2 * time.Second

var errPingPanicked = errors.New("ping panicked")

// Health answers 200 when ping succeeds and 503 otherwise. The ping is bounded to 2 s even when it ignores its
// context; the error text is never returned.
func Health(ping func(context.Context) error) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ctx, cancel := context.WithTimeout(r.Context(), healthBudget)
		defer cancel()
		done := make(chan error, 1)
		go func() {
			// The ping runs in its own goroutine, so Wrap's recover does not see its panics: answer 503 here.
			defer func() {
				if recover() != nil {
					done <- errPingPanicked
				}
			}()
			done <- ping(ctx)
		}()
		var err error
		select {
		case err = <-done:
		case <-ctx.Done():
			err = ctx.Err()
		}
		w.Header().Set("Content-Type", "application/json")
		if err != nil {
			w.WriteHeader(http.StatusServiceUnavailable)
			_, _ = io.WriteString(w, `{"status":"unavailable"}`+"\n")
			return
		}
		w.WriteHeader(http.StatusOK)
		_, _ = io.WriteString(w, `{"status":"ok"}`+"\n")
	})
}
