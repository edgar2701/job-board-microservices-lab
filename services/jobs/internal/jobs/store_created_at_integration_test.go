//go:build integration

package jobs

import (
	"context"
	"testing"
	"time"

	"github.com/google/uuid"

	"jobboard/jobs/internal/testdb"
)

// created_at must be the time of the INSERT, not the start of its transaction.
func TestCreatedAtIsNotTheTransactionStart(t *testing.T) {
	pool := testdb.New(t)
	ctx := context.Background()
	tx, err := pool.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = tx.Rollback(ctx) }()

	var start time.Time
	if err := tx.QueryRow(ctx, `SELECT now()`).Scan(&start); err != nil {
		t.Fatal(err)
	}
	if _, err := tx.Exec(ctx, `SELECT pg_sleep(1)`); err != nil {
		t.Fatal(err)
	}
	var created time.Time
	err = tx.QueryRow(ctx,
		`INSERT INTO jobs (id, owner_id, title, description, company, location)
		 VALUES ($1, $2, 'T', 'D', 'C', 'L') RETURNING created_at`,
		uuid.New(), uuid.New()).Scan(&created)
	if err != nil {
		t.Fatal(err)
	}
	if d := created.Sub(start); d < time.Second {
		t.Fatalf("created_at is %v after the transaction start; want at least 1s", d)
	}
}
