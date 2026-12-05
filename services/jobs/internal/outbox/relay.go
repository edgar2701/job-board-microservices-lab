package outbox

import (
	"context"
	"fmt"
	"log/slog"
	"sync"
	"sync/atomic"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

const (
	// lockKey is the one-key advisory lock of this relay (jobs 7003; users 7001). The migration runner in internal/db
	// takes the two-key lock (7003, 0): Postgres keeps one-key and two-key locks apart, so the two never collide.
	lockKey      = 7003
	batchSize    = 50
	pollInterval = 500 * time.Millisecond
	maxErrorText = 500
	logEvery     = time.Minute
)

// Relay publishes pending outbox rows in seq order: one transaction per batch, stopping at the first failure.
type Relay struct {
	pool    *pgxpool.Pool
	pub     Publisher
	topic   string
	backoff time.Duration

	stop     chan struct{}
	stopOnce sync.Once
	done     chan struct{}
	alive    atomic.Bool
	lastLog  time.Time // only the loop goroutine touches it
}

// NewRelay returns a relay for topic. backoff is the wait after a systemic failure (2 s in the service).
func NewRelay(pool *pgxpool.Pool, pub Publisher, topic string, backoff time.Duration) *Relay {
	return &Relay{pool: pool, pub: pub, topic: topic, backoff: backoff, stop: make(chan struct{})}
}

// RunOnce runs one batch and returns the number of rows it committed as published. A batch that another relay
// holds the lock for returns 0 and no error.
func (r *Relay) RunOnce(ctx context.Context) (int, error) {
	n, _, err := r.cycle(ctx)
	return n, err
}

type pendingRow struct {
	seq         int64
	aggregateID string
	payload     string
	traceparent *string
}

// cycle runs one batch. The bool reports whether the caller should wait the backoff rather than the poll interval:
// true after a systemic publish failure or a database failure.
func (r *Relay) cycle(ctx context.Context) (int, bool, error) {
	tx, err := r.pool.Begin(ctx)
	if err != nil {
		return 0, true, fmt.Errorf("outbox: begin: %w", err)
	}
	defer func() { _ = tx.Rollback(ctx) }() // no-op after a commit

	var locked bool
	if err := tx.QueryRow(ctx, "SELECT pg_try_advisory_xact_lock($1)", int64(lockKey)).Scan(&locked); err != nil {
		return 0, true, fmt.Errorf("outbox: lock: %w", err)
	}
	if !locked {
		return 0, false, nil
	}

	batch, err := selectBatch(ctx, tx)
	if err != nil {
		return 0, true, err
	}

	var done []int64
	var failure error
	systemic := false
	for _, p := range batch {
		err := r.pub.Publish(ctx, r.topic, p.aggregateID, []byte(p.payload), headersOf(p))
		if err == nil {
			done = append(done, p.seq)
			continue
		}
		failure = fmt.Errorf("outbox: publish seq %d: %w", p.seq, err)
		text := truncate(err.Error(), maxErrorText)
		if isPerRecord(err) {
			_, err = tx.Exec(ctx, "UPDATE outbox SET attempts = attempts + 1, last_error = $2 WHERE seq = $1", p.seq, text)
		} else {
			systemic = true
			_, err = tx.Exec(ctx, "UPDATE outbox SET last_error = $2 WHERE seq = $1", p.seq, text)
		}
		if err != nil {
			return 0, true, fmt.Errorf("outbox: record failure: %w", err)
		}
		break
	}
	if len(done) > 0 {
		if _, err := tx.Exec(ctx, "UPDATE outbox SET published_at = now(), last_error = NULL WHERE seq = ANY($1)", done); err != nil {
			return 0, true, fmt.Errorf("outbox: mark published: %w", err)
		}
	}
	if err := tx.Commit(ctx); err != nil {
		return 0, true, fmt.Errorf("outbox: commit: %w", err)
	}
	if systemic {
		r.pub.Reset() // after the batch: nothing else publishes on this relay now
	}
	if failure != nil {
		return len(done), systemic, failure
	}
	return len(done), false, nil
}

func selectBatch(ctx context.Context, tx pgx.Tx) ([]pendingRow, error) {
	rows, err := tx.Query(ctx,
		`SELECT seq, aggregate_id::text, payload::text, traceparent
		   FROM outbox WHERE published_at IS NULL ORDER BY seq LIMIT $1`, batchSize)
	if err != nil {
		return nil, fmt.Errorf("outbox: select: %w", err)
	}
	defer rows.Close()
	var out []pendingRow
	for rows.Next() {
		var p pendingRow
		if err := rows.Scan(&p.seq, &p.aggregateID, &p.payload, &p.traceparent); err != nil {
			return nil, fmt.Errorf("outbox: scan: %w", err)
		}
		out = append(out, p)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("outbox: select: %w", err)
	}
	return out, nil
}

// headersOf: the stored traceparent is sent as is (never a new one); content-type is always JSON.
func headersOf(p pendingRow) map[string]string {
	h := map[string]string{"content-type": "application/json"}
	if p.traceparent != nil {
		h["traceparent"] = *p.traceparent
	}
	return h
}

// Start runs the loop in its own goroutine until Stop. The loop never cancels a batch in flight: its context is
// detached from ctx, so a shutdown signal does not abort a publish halfway.
func (r *Relay) Start(ctx context.Context) {
	r.done = make(chan struct{})
	r.alive.Store(true)
	go r.loop(context.WithoutCancel(ctx))
}

func (r *Relay) loop(ctx context.Context) {
	defer func() {
		r.alive.Store(false)
		close(r.done)
	}()
	for {
		_, slow, err := r.cycle(ctx)
		if err != nil {
			r.logFailure(err)
		}
		wait := pollInterval
		if slow {
			wait = r.backoff
		}
		select {
		case <-r.stop:
			return
		case <-time.After(wait):
		}
	}
}

// logFailure logs at most one line a minute: the error text carries no payload.
func (r *Relay) logFailure(err error) {
	if time.Since(r.lastLog) < logEvery {
		return
	}
	r.lastLog = time.Now()
	slog.Error("outbox relay cycle failed", "error", err.Error())
}

// Stop asks the loop to exit after its current batch and waits up to timeout for it. It returns false when the batch
// did not finish in time; the caller must then leave the producer and the pool open.
func (r *Relay) Stop(ctx context.Context, timeout time.Duration) bool {
	r.stopOnce.Do(func() { close(r.stop) })
	if r.done == nil {
		return true
	}
	t := time.NewTimer(timeout)
	defer t.Stop()
	select {
	case <-r.done:
		return true
	case <-t.C:
		return false
	case <-ctx.Done():
		return false
	}
}

// Alive reports whether the loop is running.
func (r *Relay) Alive() bool { return r.alive.Load() }

func truncate(s string, n int) string {
	if len(s) <= n {
		return s
	}
	return s[:n]
}
