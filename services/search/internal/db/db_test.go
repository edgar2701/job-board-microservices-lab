//go:build integration

package db_test

import (
	"context"
	"os"
	"testing"
	"time"

	"jobboard/search/internal/db"
	"jobboard/search/internal/testdb"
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

func TestMigrateCreatesSearchJobsAndRecordsVersion1(t *testing.T) {
	pool := testdb.New(t) // migrates once
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	if err := db.Migrate(ctx, pool); err != nil {
		t.Fatalf("Migrate on an already migrated database: %v", err)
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
	if len(versions) != 1 || versions[0] != 1 {
		t.Fatalf("schema_migrations versions = %v, want [1]", versions)
	}
	var exists bool
	if err := pool.QueryRow(ctx, "SELECT to_regclass('public.search_jobs') IS NOT NULL").Scan(&exists); err != nil || !exists {
		t.Fatalf("table search_jobs missing after migrate (err %v)", err)
	}
	if err := pool.QueryRow(ctx, "SELECT to_regclass('public.processed_events') IS NOT NULL").Scan(&exists); err != nil || !exists {
		t.Fatalf("table processed_events missing after migrate (err %v)", err)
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
