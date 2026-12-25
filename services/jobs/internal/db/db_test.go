//go:build integration

package db_test

import (
	"context"
	"os"
	"slices"
	"testing"
	"time"

	"jobboard/jobs/internal/db"
	"jobboard/jobs/internal/testdb"
)

func TestMain(m *testing.M) {
	code := m.Run()
	testdb.Stop()
	os.Exit(code)
}

func TestPoolCapIsFour(t *testing.T) {
	pool := testdb.New(t)
	if got := pool.Config().MaxConns; got != 4 {
		t.Fatalf("MaxConns = %d, want 4", got)
	}
}

func TestMigrateAppliesEmbeddedFilesOnceAndIsIdempotent(t *testing.T) {
	pool := testdb.New(t) // migrates once
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	if err := db.Migrate(ctx, pool); err != nil {
		t.Fatalf("second Migrate: %v", err)
	}
	var versions []int
	rows, err := pool.Query(ctx, "SELECT version FROM schema_migrations ORDER BY version")
	if err != nil {
		t.Fatal(err)
	}
	for rows.Next() {
		var v int
		if err := rows.Scan(&v); err != nil {
			t.Fatal(err)
		}
		versions = append(versions, v)
	}
	rows.Close()
	if want := []int{1, 2, 3}; !slices.Equal(versions, want) {
		t.Fatalf("schema_migrations versions = %v, want %v", versions, want)
	}
	var exists bool
	if err := pool.QueryRow(ctx, "SELECT to_regclass('public.jobs') IS NOT NULL").Scan(&exists); err != nil || !exists {
		t.Fatalf("table jobs missing after migrate (err %v)", err)
	}
}

func TestPingSucceedsOnLiveDatabase(t *testing.T) {
	pool := testdb.New(t)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if err := db.Ping(ctx, pool); err != nil {
		t.Fatalf("Ping: %v", err)
	}
}
