// Package consumer applies jobs.events records to the search index: one record per Postgres transaction
// and the failure classes of docs/service-contract.md section 2.
package consumer

import (
	"context"

	"github.com/jackc/pgx/v5"

	"jobboard/search/internal/index"
)

// Pool is the part of *pgxpool.Pool the processor uses.
type Pool interface {
	BeginTx(ctx context.Context, opts pgx.TxOptions) (pgx.Tx, error)
}

// Indexer applies one job snapshot inside the caller's transaction (*index.Store).
type Indexer interface {
	Upsert(ctx context.Context, tx pgx.Tx, j index.Job) error
}

// Processor applies one jobs.events record in one transaction.
type Processor struct {
	Pool  Pool
	Store Indexer
}

// PoisonError marks a record that can never be applied: it goes to the DLQ at once.
type PoisonError struct {
	Reason string
}

func (e *PoisonError) Error() string {
	return "poison record: " + e.Reason
}

// Class is the failure class of a record error.
type Class int

const (
	// Poison is a *PoisonError: the DLQ at once.
	Poison Class = iota
	// Outage is a database or connection outage: retry forever with backoff, never the DLQ.
	Outage
	// Record is any other error: a few retries, then the DLQ.
	Record
)
