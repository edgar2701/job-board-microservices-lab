package db

import (
	"testing"
	"time"
)

// A Postgres that accepts connections but never answers must not stall the consumer: the pool bounds the
// connect and the statement time.
func TestPoolConfigBoundsConnectAndStatementTime(t *testing.T) {
	cfg, err := poolConfig("postgres://search_svc:pw@127.0.0.1:5432/search")
	if err != nil {
		t.Fatal(err)
	}
	if got := cfg.ConnConfig.ConnectTimeout; got != 5*time.Second {
		t.Fatalf("connect timeout = %v; want 5s", got)
	}
	if got := cfg.ConnConfig.RuntimeParams["statement_timeout"]; got != "5000" {
		t.Fatalf("statement_timeout = %q; want \"5000\" (ms)", got)
	}
	if cfg.MaxConns != 4 {
		t.Fatalf("max conns = %d; want 4", cfg.MaxConns)
	}
}
