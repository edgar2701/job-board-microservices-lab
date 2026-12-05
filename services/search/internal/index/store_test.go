//go:build integration

package index

import (
	"context"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"

	"jobboard/search/internal/testdb"
)

func TestMain(m *testing.M) {
	code := m.Run()
	testdb.Stop()
	os.Exit(code)
}

var created = time.Date(2026, 11, 1, 10, 0, 0, 0, time.UTC)

func newJob(title, description, company, location string) Job {
	return Job{
		ID:          uuid.New(),
		Title:       title,
		Description: description,
		Company:     company,
		Location:    location,
		Status:      "open",
		CreatedAt:   created,
	}
}

func closedCopy(j Job) Job {
	at := created.Add(time.Hour)
	j.Status = "closed"
	j.ClosedAt = &at
	return j
}

// apply runs one upsert in its own transaction, as the event processor does.
func apply(t *testing.T, pool *pgxpool.Pool, s *Store, j Job) {
	t.Helper()
	ctx := context.Background()
	tx, err := pool.Begin(ctx)
	if err != nil {
		t.Fatalf("begin: %v", err)
	}
	if err := s.Upsert(ctx, tx, j); err != nil {
		_ = tx.Rollback(ctx)
		t.Fatalf("Upsert: %v", err)
	}
	if err := tx.Commit(ctx); err != nil {
		t.Fatalf("commit: %v", err)
	}
}

func searchIDs(t *testing.T, s *Store, p Params) []uuid.UUID {
	t.Helper()
	hits, err := s.Search(context.Background(), p)
	if err != nil {
		t.Fatalf("Search(%+v): %v", p, err)
	}
	ids := make([]uuid.UUID, 0, len(hits))
	for _, h := range hits {
		ids = append(ids, h.ID)
	}
	return ids
}

func TestUpsertClosedWinsOverCreated(t *testing.T) {
	pool := testdb.New(t)
	s := NewStore(pool)
	ctx := context.Background()

	j := newJob("Go engineer", "builds services", "Acme", "Berlin")
	apply(t, pool, s, j)
	apply(t, pool, s, closedCopy(j))
	apply(t, pool, s, j) // a late created event must not reopen the job

	var status string
	var closedAt *time.Time
	if err := pool.QueryRow(ctx, "SELECT status, closed_at FROM search_jobs WHERE id = $1", j.ID).Scan(&status, &closedAt); err != nil {
		t.Fatal(err)
	}
	if status != "closed" {
		t.Fatalf("status = %q after created, closed, created; want closed", status)
	}
	if closedAt == nil {
		t.Fatal("closed_at is NULL for a closed job")
	}
}

func TestUpsertIsIdempotent(t *testing.T) {
	pool := testdb.New(t)
	s := NewStore(pool)
	ctx := context.Background()

	j := newJob("Go engineer", "builds services", "Acme", "Berlin")
	apply(t, pool, s, j)
	apply(t, pool, s, j)

	var n int
	var title string
	if err := pool.QueryRow(ctx, "SELECT count(*), max(title) FROM search_jobs WHERE id = $1", j.ID).Scan(&n, &title); err != nil {
		t.Fatal(err)
	}
	if n != 1 || title != "Go engineer" {
		t.Fatalf("rows = %d title = %q, want one row titled Go engineer", n, title)
	}
}

func TestSearchRanksTitleAboveDescription(t *testing.T) {
	pool := testdb.New(t)
	s := NewStore(pool)

	inDescription := newJob("Backend developer", "we value golang experience", "Acme", "Berlin")
	inTitle := newJob("Golang engineer", "we build services", "Acme", "Berlin")
	apply(t, pool, s, inDescription)
	apply(t, pool, s, inTitle)

	ids := searchIDs(t, s, Params{Q: "golang", Limit: 20})
	if len(ids) != 2 || ids[0] != inTitle.ID || ids[1] != inDescription.ID {
		t.Fatalf("order = %v, want title match %s first then description match %s", ids, inTitle.ID, inDescription.ID)
	}
}

func TestSearchOnlyOpen(t *testing.T) {
	pool := testdb.New(t)
	s := NewStore(pool)

	open := newJob("Kotlin developer", "mobile apps", "Acme", "Madrid")
	gone := newJob("Kotlin lead", "mobile apps", "Acme", "Madrid")
	apply(t, pool, s, open)
	apply(t, pool, s, closedCopy(gone))

	ids := searchIDs(t, s, Params{Q: "kotlin", Limit: 20})
	if len(ids) != 1 || ids[0] != open.ID {
		t.Fatalf("results = %v, want only the open job %s", ids, open.ID)
	}
}

func TestSearchLocationFilterIsCaseInsensitive(t *testing.T) {
	pool := testdb.New(t)
	s := NewStore(pool)

	berlin := newJob("Python developer", "data pipelines", "Acme", "Berlin")
	madrid := newJob("Python developer", "data pipelines", "Acme", "Madrid")
	apply(t, pool, s, berlin)
	apply(t, pool, s, madrid)

	ids := searchIDs(t, s, Params{Q: "python", Location: "BERLIN", Limit: 20})
	if len(ids) != 1 || ids[0] != berlin.ID {
		t.Fatalf("location filter BERLIN returned %v, want only %s", ids, berlin.ID)
	}
}

func TestSearchStemming(t *testing.T) {
	pool := testdb.New(t)
	s := NewStore(pool)

	j := newJob("Platform engineer", "runs the cluster", "Acme", "Berlin")
	apply(t, pool, s, j)

	ids := searchIDs(t, s, Params{Q: "engineers", Limit: 20})
	if len(ids) != 1 || ids[0] != j.ID {
		t.Fatalf("query engineers returned %v, want %s (english stemming)", ids, j.ID)
	}
}

func TestSearchUsesGinIndex(t *testing.T) {
	pool := testdb.New(t)
	ctx := context.Background()

	conn, err := pool.Acquire(ctx)
	if err != nil {
		t.Fatalf("acquire: %v", err)
	}
	defer conn.Release()

	if _, err := conn.Exec(ctx, `INSERT INTO search_jobs (id, title, description, company, location, status, created_at)
		SELECT gen_random_uuid(), 'job ' || g, 'description words ' || g, 'company ' || g, 'city ' || g, 'open', now()
		FROM generate_series(1, 2000) AS g`); err != nil {
		t.Fatalf("seed: %v", err)
	}
	if _, err := conn.Exec(ctx, "ANALYZE search_jobs"); err != nil {
		t.Fatalf("analyze: %v", err)
	}

	tx, err := conn.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = tx.Rollback(ctx) }()
	if _, err := tx.Exec(ctx, "SET LOCAL enable_seqscan = off"); err != nil {
		t.Fatal(err)
	}
	sql, args := searchQuery(Params{Q: "description", Limit: 20})
	rows, err := tx.Query(ctx, "EXPLAIN "+sql, args...)
	if err != nil {
		t.Fatalf("EXPLAIN: %v", err)
	}
	var plan strings.Builder
	for rows.Next() {
		var line string
		if err := rows.Scan(&line); err != nil {
			t.Fatal(err)
		}
		plan.WriteString(line + "\n")
	}
	if err := rows.Err(); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(plan.String(), "search_jobs_tsv_idx") {
		t.Fatalf("plan does not use the GIN index:\n%s", plan.String())
	}
}
