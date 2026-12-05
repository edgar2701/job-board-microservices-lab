//go:build integration

// Package testdb gives tests a migrated Postgres database. One container serves the whole test binary
// (started on first use); every call to New creates a fresh database that is closed when the test ends.
package testdb

import (
	"context"
	"fmt"
	"net/url"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/testcontainers/testcontainers-go"
	tcpostgres "github.com/testcontainers/testcontainers-go/modules/postgres"

	"jobboard/search/internal/db"
)

const image = "postgres:17-alpine"

var (
	once      sync.Once
	container *tcpostgres.PostgresContainer
	baseURL   string
	startErr  error
)

func start() {
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Minute)
	defer cancel()
	c, err := tcpostgres.Run(ctx, image,
		tcpostgres.WithDatabase("postgres"),
		tcpostgres.WithUsername("testadmin"),
		tcpostgres.WithPassword("testadmin"),
		tcpostgres.BasicWaitStrategies(),
	)
	if err != nil {
		startErr = fmt.Errorf("start postgres container: %w", err)
		return
	}
	container = c
	dsn, err := c.ConnectionString(ctx, "sslmode=disable")
	if err != nil {
		startErr = fmt.Errorf("postgres connection string: %w", err)
		return
	}
	baseURL = dsn
}

// Stop terminates the shared container. Call it from TestMain; Ryuk removes it anyway if the process dies.
func Stop() {
	if container == nil {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	_ = testcontainers.TerminateContainer(container, testcontainers.StopContext(ctx))
}

// New returns a pool to a fresh, migrated database. The pool is closed in t.Cleanup.
func New(t *testing.T) *pgxpool.Pool {
	t.Helper()
	once.Do(start)
	if startErr != nil {
		t.Fatalf("testdb: %v", startErr)
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Minute)
	defer cancel()

	name := "t" + strings.ReplaceAll(uuid.NewString(), "-", "")
	admin, err := pgx.Connect(ctx, baseURL)
	if err != nil {
		t.Fatalf("testdb: connect admin: %v", err)
	}
	if _, err := admin.Exec(ctx, "CREATE DATABASE "+name); err != nil {
		_ = admin.Close(ctx)
		t.Fatalf("testdb: create database: %v", err)
	}
	_ = admin.Close(ctx)

	pool, err := db.Open(ctx, withDatabase(t, baseURL, name))
	if err != nil {
		t.Fatalf("testdb: open pool: %v", err)
	}
	t.Cleanup(pool.Close)
	if err := db.Migrate(ctx, pool); err != nil {
		t.Fatalf("testdb: migrate: %v", err)
	}
	return pool
}

func withDatabase(t *testing.T, base, name string) string {
	t.Helper()
	u, err := url.Parse(base)
	if err != nil {
		t.Fatalf("testdb: parse base url: %v", err)
	}
	u.Path = "/" + name
	return u.String()
}
