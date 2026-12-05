//go:build integration

package consumer

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"strings"
	"testing"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"jobboard/search/internal/index"
	"jobboard/search/internal/testdb"
)

func TestMain(m *testing.M) {
	code := m.Run()
	testdb.Stop()
	os.Exit(code)
}

const ownerID = "22222222-2222-4222-8222-222222222222"

// snapshot is a valid jobs.events data object.
func snapshot(jobID, status string, closedAt any) map[string]any {
	return map[string]any{
		"id":          jobID,
		"owner_id":    ownerID,
		"title":       "Go engineer",
		"description": "builds services",
		"company":     "Acme",
		"location":    "Berlin",
		"status":      status,
		"created_at":  "2026-11-01T10:00:00Z",
		"closed_at":   closedAt,
	}
}

// envelope is a valid jobs.events envelope around data.
func envelope(eventID, typ string, data map[string]any) map[string]any {
	return map[string]any{
		"id":          eventID,
		"type":        typ,
		"version":     1,
		"occurred_at": "2026-11-01T10:00:00Z",
		"trace_id":    nil,
		"data":        data,
	}
}

func encode(t *testing.T, v any) []byte {
	t.Helper()
	b, err := json.Marshal(v)
	if err != nil {
		t.Fatalf("encode: %v", err)
	}
	return b
}

func openEvent(t *testing.T, eventID, jobID string) []byte {
	t.Helper()
	return encode(t, envelope(eventID, "job.created", snapshot(jobID, "open", nil)))
}

func closeEvent(t *testing.T, eventID, jobID string) []byte {
	t.Helper()
	return encode(t, envelope(eventID, "job.closed", snapshot(jobID, "closed", "2026-11-01T11:00:00Z")))
}

func newProcessor(pool *pgxpool.Pool) *Processor {
	return &Processor{Pool: pool, Store: index.NewStore(pool)}
}

// mustProcess applies one record whose key is the job id.
func mustProcess(t *testing.T, p *Processor, jobID string, value []byte) {
	t.Helper()
	if err := p.Process(context.Background(), []byte(jobID), value); err != nil {
		t.Fatalf("Process: %v", err)
	}
}

func count(t *testing.T, pool *pgxpool.Pool, sql string, args ...any) int {
	t.Helper()
	var n int
	if err := pool.QueryRow(context.Background(), sql, args...).Scan(&n); err != nil {
		t.Fatalf("count %q: %v", sql, err)
	}
	return n
}

func statusOf(t *testing.T, pool *pgxpool.Pool, jobID string) string {
	t.Helper()
	var s string
	if err := pool.QueryRow(context.Background(), "SELECT status FROM search_jobs WHERE id = $1", jobID).Scan(&s); err != nil {
		t.Fatalf("status of %s: %v", jobID, err)
	}
	return s
}

func TestProcessCreatedThenClosed(t *testing.T) {
	pool := testdb.New(t)
	p := newProcessor(pool)
	job := uuid.NewString()

	mustProcess(t, p, job, openEvent(t, uuid.NewString(), job))
	if got := statusOf(t, pool, job); got != "open" {
		t.Fatalf("after created: status %q, want open", got)
	}
	mustProcess(t, p, job, closeEvent(t, uuid.NewString(), job))
	if got := statusOf(t, pool, job); got != "closed" {
		t.Fatalf("after closed: status %q, want closed", got)
	}
	if n := count(t, pool, "SELECT count(*) FROM processed_events WHERE consumer = 'search.jobs'"); n != 2 {
		t.Fatalf("processed_events = %d, want 2", n)
	}
}

func TestProcessClosedBeforeCreated(t *testing.T) {
	pool := testdb.New(t)
	p := newProcessor(pool)
	job := uuid.NewString()

	mustProcess(t, p, job, closeEvent(t, uuid.NewString(), job))
	mustProcess(t, p, job, openEvent(t, uuid.NewString(), job))
	if got := statusOf(t, pool, job); got != "closed" {
		t.Fatalf("closed then late created: status %q, want closed", got)
	}
}

func TestProcessDuplicateEventIsNoOp(t *testing.T) {
	pool := testdb.New(t)
	p := newProcessor(pool)
	job := uuid.NewString()
	event := uuid.NewString()

	mustProcess(t, p, job, openEvent(t, event, job))
	mustProcess(t, p, job, openEvent(t, event, job))
	if n := count(t, pool, "SELECT count(*) FROM processed_events WHERE event_id = $1", event); n != 1 {
		t.Fatalf("processed_events for the duplicate = %d, want 1", n)
	}
	if n := count(t, pool, "SELECT count(*) FROM search_jobs"); n != 1 {
		t.Fatalf("search_jobs rows = %d, want 1", n)
	}
	if got := statusOf(t, pool, job); got != "open" {
		t.Fatalf("status %q, want open", got)
	}
}

func TestProcessReplayOfWholeStream(t *testing.T) {
	pool := testdb.New(t)
	p := newProcessor(pool)
	job := uuid.NewString()

	// Six distinct events for one job: created, created again, closed, late created, closed, created.
	stream := [][]byte{
		openEvent(t, uuid.NewString(), job),
		openEvent(t, uuid.NewString(), job),
		closeEvent(t, uuid.NewString(), job),
		openEvent(t, uuid.NewString(), job),
		closeEvent(t, uuid.NewString(), job),
		openEvent(t, uuid.NewString(), job),
	}
	for pass := 0; pass < 2; pass++ {
		for _, v := range stream {
			mustProcess(t, p, job, v)
		}
	}
	for i := len(stream) - 1; i >= 0; i-- {
		mustProcess(t, p, job, stream[i])
	}
	if n := count(t, pool, "SELECT count(*) FROM search_jobs"); n != 1 {
		t.Fatalf("search_jobs rows = %d, want 1", n)
	}
	if got := statusOf(t, pool, job); got != "closed" {
		t.Fatalf("status %q, want closed", got)
	}
	if n := count(t, pool, "SELECT count(*) FROM processed_events"); n != len(stream) {
		t.Fatalf("processed_events = %d, want %d", n, len(stream))
	}
}

func TestProcessSkipsUnknownTypeBeforeKeyCheck(t *testing.T) {
	pool := testdb.New(t)
	p := newProcessor(pool)
	job := uuid.NewString()

	// Valid envelope, unknown type, and a key that does not match data.id: skipped, not poison.
	value := encode(t, envelope(uuid.NewString(), "job.updated", snapshot(job, "open", nil)))
	if err := p.Process(context.Background(), []byte(uuid.NewString()), value); err != nil {
		t.Fatalf("unknown type: got %v, want nil", err)
	}
	if n := count(t, pool, "SELECT count(*) FROM search_jobs"); n != 0 {
		t.Fatalf("search_jobs rows = %d, want 0", n)
	}
	if n := count(t, pool, "SELECT count(*) FROM processed_events"); n != 0 {
		t.Fatalf("processed_events rows = %d, want 0", n)
	}
}

// failingIndexer stands in for an Upsert that fails after the transaction has begun.
type failingIndexer struct{}

func (failingIndexer) Upsert(ctx context.Context, tx pgx.Tx, j index.Job) error {
	return errors.New("injected upsert failure")
}

func TestProcessAtomicity(t *testing.T) {
	ctx := context.Background()

	t.Run("upsert fails", func(t *testing.T) {
		pool := testdb.New(t)
		p := &Processor{Pool: pool, Store: failingIndexer{}}
		job := uuid.NewString()
		if err := p.Process(ctx, []byte(job), openEvent(t, uuid.NewString(), job)); err == nil {
			t.Fatal("Process: got nil, want the injected error")
		}
		if n := count(t, pool, "SELECT count(*) FROM search_jobs"); n != 0 {
			t.Fatalf("search_jobs rows = %d, want 0", n)
		}
		if n := count(t, pool, "SELECT count(*) FROM processed_events"); n != 0 {
			t.Fatalf("processed_events rows = %d, want 0", n)
		}
	})

	t.Run("failure after the processed_events insert", func(t *testing.T) {
		// The Processor inserts processed_events after the upsert; a trigger on that insert makes the later
		// step fail, so the upsert must roll back with it.
		pool := testdb.New(t)
		if _, err := pool.Exec(ctx, `CREATE FUNCTION fail_after_event() RETURNS trigger AS $$
BEGIN RAISE EXCEPTION 'injected failure after insert'; END $$ LANGUAGE plpgsql`); err != nil {
			t.Fatalf("create function: %v", err)
		}
		if _, err := pool.Exec(ctx, `CREATE TRIGGER fail_after_event AFTER INSERT ON processed_events
FOR EACH ROW EXECUTE FUNCTION fail_after_event()`); err != nil {
			t.Fatalf("create trigger: %v", err)
		}
		p := newProcessor(pool)
		job := uuid.NewString()
		if err := p.Process(ctx, []byte(job), openEvent(t, uuid.NewString(), job)); err == nil {
			t.Fatal("Process: got nil, want the injected error")
		}
		if n := count(t, pool, "SELECT count(*) FROM search_jobs"); n != 0 {
			t.Fatalf("search_jobs rows = %d, want 0 (upsert must roll back)", n)
		}
		if n := count(t, pool, "SELECT count(*) FROM processed_events"); n != 0 {
			t.Fatalf("processed_events rows = %d, want 0", n)
		}
	})
}

type poisonCase struct {
	name   string
	key    string                   // "" means the job id
	raw    []byte                   // when set, this is the whole record value
	mutate func(env map[string]any) // applied to a valid job.created envelope otherwise
}

func dataOf(env map[string]any) map[string]any {
	return env["data"].(map[string]any)
}

func setEnv(k string, v any) func(map[string]any) {
	return func(env map[string]any) { env[k] = v }
}

func setData(k string, v any) func(map[string]any) {
	return func(env map[string]any) { dataOf(env)[k] = v }
}

func dropEnv(k string) func(map[string]any) {
	return func(env map[string]any) { delete(env, k) }
}

func dropData(k string) func(map[string]any) {
	return func(env map[string]any) { delete(dataOf(env), k) }
}

// poisonCases is the table of poison cases. Each case must return *PoisonError and write nothing.
func poisonCases(t *testing.T) []poisonCase {
	t.Helper()
	eventID := uuid.NewString()
	job := uuid.NewString()
	valid := encode(t, envelope(eventID, "job.created", snapshot(job, "open", nil)))
	cases := []poisonCase{
		{name: "junk bytes", raw: []byte{0xff, 0xfe, 0x00, 0x01}},
		{name: "empty value", raw: []byte{}},
		{name: "invalid UTF-8 inside a string", raw: []byte(strings.Replace(string(valid), "Go engineer", "Go \xffengineer", 1))},
		{name: "JSON array", raw: []byte(`[]`)},
		{name: "JSON null", raw: []byte(`null`)},
		{name: "trailing garbage", raw: append(append([]byte{}, valid...), []byte(" x")...)},
		{name: "two objects", raw: append(append([]byte{}, valid...), valid...)},
		{name: "id not a UUID", mutate: setEnv("id", "1-1-1-1-1")},
		{name: "id uppercase", mutate: setEnv("id", strings.ToUpper(eventID))},
		{name: "data.id not a UUID", key: "1-1-1-1-1", mutate: setData("id", "1-1-1-1-1")},
		{name: "data.id uppercase with the same key", key: strings.ToUpper(job), mutate: setData("id", strings.ToUpper(job))},
		{name: "owner_id uppercase", mutate: setData("owner_id", strings.ToUpper(uuid.NewString()))},
		{name: "key differs from data.id", key: uuid.NewString()},
		{name: "version 0", mutate: setEnv("version", 0)},
		{name: "version 2", mutate: setEnv("version", 2)},
		{name: "occurred_at without Z", mutate: setEnv("occurred_at", "2026-11-01T10:00:00+00:00")},
		{name: "trace_id of 31 characters", mutate: setEnv("trace_id", strings.Repeat("a", 31))},
		{name: "trace_id uppercase", mutate: setEnv("trace_id", strings.Repeat("A", 32))},
		{name: "status pending", mutate: setData("status", "pending")},
		{name: "owner_id not a UUID", mutate: setData("owner_id", "me")},
		{name: "empty title", mutate: setData("title", "")},
		{name: "title of 121 characters", mutate: setData("title", strings.Repeat("t", 121))},
		{name: "empty description", mutate: setData("description", "")},
		{name: "description of 4001 characters", mutate: setData("description", strings.Repeat("d", 4001))},
		{name: "company of 121 characters", mutate: setData("company", strings.Repeat("c", 121))},
		{name: "empty location", mutate: setData("location", "")},
		{name: "created_at not RFC 3339", mutate: setData("created_at", "yesterday")},
		{name: "closed_at not RFC 3339", mutate: setData("closed_at", "soon")},
	}
	for _, f := range []string{"id", "type", "version", "occurred_at", "trace_id", "data"} {
		cases = append(cases, poisonCase{name: "missing envelope " + f, mutate: dropEnv(f)})
	}
	for _, f := range []string{"id", "owner_id", "title", "description", "company", "location", "status", "created_at", "closed_at"} {
		cases = append(cases, poisonCase{name: "missing data " + f, mutate: dropData(f)})
	}
	return cases
}

func TestProcessPoison(t *testing.T) {
	pool := testdb.New(t)
	p := newProcessor(pool)
	ctx := context.Background()

	for _, tc := range poisonCases(t) {
		t.Run(tc.name, func(t *testing.T) {
			job := uuid.NewString()
			value := tc.raw
			if value == nil {
				env := envelope(uuid.NewString(), "job.created", snapshot(job, "open", nil))
				if tc.mutate != nil {
					tc.mutate(env)
				}
				value = encode(t, env)
			}
			key := tc.key
			if key == "" {
				key = job
			}
			err := p.Process(ctx, []byte(key), value)
			var pe *PoisonError
			if !errors.As(err, &pe) {
				t.Fatalf("Process: got %v (%T), want *PoisonError", err, err)
			}
			if n := count(t, pool, "SELECT count(*) FROM search_jobs"); n != 0 {
				t.Fatalf("search_jobs rows = %d after poison, want 0", n)
			}
			if n := count(t, pool, "SELECT count(*) FROM processed_events"); n != 0 {
				t.Fatalf("processed_events rows = %d after poison, want 0", n)
			}
		})
	}
}
