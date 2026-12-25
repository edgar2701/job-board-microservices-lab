// Package db opens the Postgres pool, applies the embedded migrations and pings the database.
// Error messages are fixed strings: they never echo the database URL.
package db

import (
	"context"
	"errors"
	"fmt"
	"io/fs"
	"regexp"
	"sort"
	"strconv"
	"time"

	"github.com/exaring/otelpgx"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"jobboard/search/migrations"
)

const (
	maxConns = 4
	// migrateLockClass and migrateLockObj form the two-key advisory lock used by Migrate.
	// Search has no relay and publishes nothing, so no other lock of this service needs a key.
	migrateLockClass = 7006
	migrateLockObj   = 0
)

// connectTimeout and statementTimeoutMs bound what a Postgres that accepts connections but does not answer can
// hold: without them a query waits forever and the consumer partition stalls.
const (
	connectTimeout     = 5 * time.Second
	statementTimeoutMs = "5000"
)

var migrationName = regexp.MustCompile(`^V([0-9]+)__[A-Za-z0-9_]+\.sql$`)

// poolConfig is the configuration of Open. Errors never echo the URL.
func poolConfig(url string) (*pgxpool.Config, error) {
	cfg, err := pgxpool.ParseConfig(url)
	if err != nil {
		return nil, errors.New("DATABASE_URL is not a valid Postgres URL")
	}
	cfg.MaxConns = maxConns
	cfg.ConnConfig.ConnectTimeout = connectTimeout
	if cfg.ConnConfig.RuntimeParams == nil {
		cfg.ConnConfig.RuntimeParams = map[string]string{}
	}
	cfg.ConnConfig.RuntimeParams["statement_timeout"] = statementTimeoutMs
	cfg.ConnConfig.Tracer = otelpgx.NewTracer()
	return cfg, nil
}

// Open creates the pool (at most 4 connections). It does not connect; Migrate and Ping do.
// The otelpgx tracer uses the global tracer provider, so tracing needs no change here.
func Open(ctx context.Context, url string) (*pgxpool.Pool, error) {
	cfg, err := poolConfig(url)
	if err != nil {
		return nil, err
	}
	pool, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		return nil, errors.New("cannot create the database pool")
	}
	return pool, nil
}

// Ping reports whether the database answers. The error is for the caller to log or discard, never to return to clients.
func Ping(ctx context.Context, pool *pgxpool.Pool) error {
	return pool.Ping(ctx)
}

type migration struct {
	version int
	name    string
	sql     string
}

func loadMigrations() ([]migration, error) {
	entries, err := fs.ReadDir(migrations.FS, ".")
	if err != nil {
		return nil, errors.New("cannot read embedded migrations")
	}
	var out []migration
	seen := map[int]bool{}
	for _, e := range entries {
		if e.IsDir() {
			continue
		}
		m := migrationName.FindStringSubmatch(e.Name())
		if m == nil {
			return nil, fmt.Errorf("migration file name %q does not match V<n>__<name>.sql", e.Name())
		}
		v, err := strconv.Atoi(m[1])
		if err != nil || v < 1 {
			return nil, fmt.Errorf("migration file %q has an invalid version", e.Name())
		}
		if seen[v] {
			return nil, fmt.Errorf("two migrations use version %d", v)
		}
		seen[v] = true
		body, err := fs.ReadFile(migrations.FS, e.Name())
		if err != nil {
			return nil, fmt.Errorf("cannot read migration %q", e.Name())
		}
		out = append(out, migration{version: v, name: e.Name(), sql: string(body)})
	}
	sort.Slice(out, func(i, j int) bool { return out[i].version < out[j].version })
	return out, nil
}

// Migrate applies every embedded migration that is not recorded in schema_migrations, in version order.
// All of it runs in one transaction under an advisory lock, so concurrent starts wait for each other.
func Migrate(ctx context.Context, pool *pgxpool.Pool) error {
	migs, err := loadMigrations()
	if err != nil {
		return err
	}
	tx, err := pool.Begin(ctx)
	if err != nil {
		return errors.New("cannot start the migration transaction")
	}
	defer func() { _ = tx.Rollback(ctx) }() // no-op after a successful commit

	if _, err := tx.Exec(ctx, "SELECT pg_advisory_xact_lock($1, $2)", migrateLockClass, migrateLockObj); err != nil {
		return errors.New("cannot take the migration lock")
	}
	if _, err := tx.Exec(ctx, `CREATE TABLE IF NOT EXISTS schema_migrations (
		version    int PRIMARY KEY,
		name       text NOT NULL,
		applied_at timestamptz NOT NULL DEFAULT now())`); err != nil {
		return errors.New("cannot create schema_migrations")
	}
	applied, err := appliedVersions(ctx, tx)
	if err != nil {
		return err
	}
	for _, m := range migs {
		if applied[m.version] {
			continue
		}
		if _, err := tx.Exec(ctx, m.sql); err != nil {
			return fmt.Errorf("migration %s failed: %w", m.name, err)
		}
		if _, err := tx.Exec(ctx, "INSERT INTO schema_migrations (version, name) VALUES ($1, $2)", m.version, m.name); err != nil {
			return fmt.Errorf("recording migration %s failed: %w", m.name, err)
		}
	}
	if err := tx.Commit(ctx); err != nil {
		return errors.New("cannot commit migrations")
	}
	return nil
}

func appliedVersions(ctx context.Context, tx pgx.Tx) (map[int]bool, error) {
	rows, err := tx.Query(ctx, "SELECT version FROM schema_migrations")
	if err != nil {
		return nil, errors.New("cannot read schema_migrations")
	}
	defer rows.Close()
	out := map[int]bool{}
	for rows.Next() {
		var v int
		if err := rows.Scan(&v); err != nil {
			return nil, errors.New("cannot read schema_migrations")
		}
		out[v] = true
	}
	if err := rows.Err(); err != nil {
		return nil, errors.New("cannot read schema_migrations")
	}
	return out, nil
}
