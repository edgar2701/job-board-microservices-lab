//go:build integration

package outbox

import (
	"context"
	"encoding/hex"
	"encoding/json"
	"os"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/twmb/franz-go/pkg/kerr"
	"go.opentelemetry.io/otel/trace"

	"jobboard/jobs/internal/testdb"
)

func TestMain(m *testing.M) {
	code := m.Run()
	testdb.Stop()
	os.Exit(code)
}

const (
	testTraceHex = "4bf92f3577b34da6a3ce929d0e0e4736"
	testSpanHex  = "00f067aa0ba902b7"
	testTP       = "00-" + testTraceHex + "-" + testSpanHex + "-01"
)

func mustTraceID(s string) trace.TraceID {
	b, err := hex.DecodeString(s)
	if err != nil {
		panic(err)
	}
	var id trace.TraceID
	copy(id[:], b)
	return id
}

func mustSpanID(s string) trace.SpanID {
	b, err := hex.DecodeString(s)
	if err != nil {
		panic(err)
	}
	var id trace.SpanID
	copy(id[:], b)
	return id
}

// sampledCtx carries a valid, sampled span context, as the request span would.
func sampledCtx() context.Context {
	sc := trace.NewSpanContext(trace.SpanContextConfig{
		TraceID:    mustTraceID(testTraceHex),
		SpanID:     mustSpanID(testSpanHex),
		TraceFlags: trace.FlagsSampled,
	})
	return trace.ContextWithSpanContext(context.Background(), sc)
}

type eventData struct {
	Title string `json:"title"`
}

// insertOne writes one outbox row in its own transaction, as the jobs store does inside its write transaction.
func insertOne(t *testing.T, ctx context.Context, pool *pgxpool.Pool, aggregate uuid.UUID, typ string) {
	t.Helper()
	tx, err := pool.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = tx.Rollback(ctx) }()
	if err := Insert(ctx, tx, aggregate, typ, eventData{Title: "t"}, time.Now()); err != nil {
		t.Fatalf("Insert: %v", err)
	}
	if err := tx.Commit(ctx); err != nil {
		t.Fatal(err)
	}
}

// seedRows writes n rows under a sampled span and returns their aggregate ids in seq order.
func seedRows(t *testing.T, pool *pgxpool.Pool, n int) []uuid.UUID {
	t.Helper()
	ctx := sampledCtx()
	out := make([]uuid.UUID, n)
	for i := range out {
		out[i] = uuid.New()
		insertOne(t, ctx, pool, out[i], "job.created")
	}
	return out
}

func scalar(t *testing.T, pool *pgxpool.Pool, q string, args ...any) int {
	t.Helper()
	var n int
	if err := pool.QueryRow(context.Background(), q, args...).Scan(&n); err != nil {
		t.Fatal(err)
	}
	return n
}

// Insert: the envelope and the stored traceparent.

func TestInsertWithoutSpanStoresNullTraceColumns(t *testing.T) {
	pool := testdb.New(t)
	ctx := context.Background()
	insertOne(t, ctx, pool, uuid.New(), "job.closed")
	var tp *string
	var traceID *string
	var envID, rowID string
	err := pool.QueryRow(ctx, `SELECT traceparent, payload->>'trace_id', payload->>'id', id::text FROM outbox`).
		Scan(&tp, &traceID, &envID, &rowID)
	if err != nil {
		t.Fatal(err)
	}
	if tp != nil || traceID != nil {
		t.Fatalf("traceparent %v trace_id %v without a span, want NULL", tp, traceID)
	}
	if envID != rowID {
		t.Fatalf("envelope id %s != row id %s", envID, rowID)
	}
}

func TestInsertWithSampledSpanStoresTraceparentAndEnvelope(t *testing.T) {
	pool := testdb.New(t)
	ctx := sampledCtx()
	agg := uuid.New()
	insertOne(t, ctx, pool, agg, "job.created")
	var tp, traceID, envID, rowID, occurred, version, typ, dataTitle string
	err := pool.QueryRow(ctx, `SELECT traceparent, payload->>'trace_id', payload->>'id', id::text,
	        payload->>'occurred_at', payload->>'version', payload->>'type', payload->'data'->>'title' FROM outbox`).
		Scan(&tp, &traceID, &envID, &rowID, &occurred, &version, &typ, &dataTitle)
	if err != nil {
		t.Fatal(err)
	}
	if tp != testTP {
		t.Fatalf("stored traceparent %q, want %q", tp, testTP)
	}
	if traceID != testTraceHex {
		t.Fatalf("envelope trace_id %q, want %q", traceID, testTraceHex)
	}
	if envID != rowID {
		t.Fatalf("envelope id %s != row id %s", envID, rowID)
	}
	if !strings.HasSuffix(occurred, "Z") {
		t.Fatalf("occurred_at %q does not end with Z", occurred)
	}
	if version != "1" || typ != "job.created" || dataTitle != "t" {
		t.Fatalf("envelope version %s type %s title %s", version, typ, dataTitle)
	}
}

// Relay: publishing, ordering, failure handling.

type call struct {
	topic   string
	key     string
	value   []byte
	headers map[string]string
}

// fakePublisher records every publish. hook decides the outcome of call n (1-based); nil means success.
type fakePublisher struct {
	mu     sync.Mutex
	calls  []call
	resets int
	hook   func(n int) error
}

func (f *fakePublisher) Publish(_ context.Context, topic, key string, value []byte, headers map[string]string) error {
	f.mu.Lock()
	f.calls = append(f.calls, call{topic: topic, key: key, value: value, headers: headers})
	n := len(f.calls)
	hook := f.hook
	f.mu.Unlock()
	if hook != nil {
		return hook(n)
	}
	return nil
}

func (f *fakePublisher) Reset() {
	f.mu.Lock()
	f.resets++
	f.mu.Unlock()
}

func (f *fakePublisher) Close() {}

func (f *fakePublisher) snapshot() []call {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]call(nil), f.calls...)
}

func (f *fakePublisher) resetCount() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.resets
}

func TestRunOncePublishesInSeqOrderWithKeyAndHeaders(t *testing.T) {
	pool := testdb.New(t)
	aggs := seedRows(t, pool, 5)
	pub := &fakePublisher{}
	n, err := NewRelay(pool, pub, "jobs.events", 0).RunOnce(context.Background())
	if err != nil || n != 5 {
		t.Fatalf("RunOnce = %d, %v; want 5, nil", n, err)
	}
	calls := pub.snapshot()
	if len(calls) != 5 {
		t.Fatalf("publishes = %d, want 5", len(calls))
	}
	rows, err := pool.Query(context.Background(), "SELECT id::text, traceparent FROM outbox ORDER BY seq")
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	i := 0
	for rows.Next() {
		var rowID string
		var tp *string
		if err := rows.Scan(&rowID, &tp); err != nil {
			t.Fatal(err)
		}
		c := calls[i]
		if c.topic != "jobs.events" || c.key != aggs[i].String() {
			t.Errorf("call %d: topic %q key %q, want jobs.events and %s", i, c.topic, c.key, aggs[i])
		}
		if len(c.headers) != 2 || c.headers["content-type"] != "application/json" || c.headers["traceparent"] != testTP {
			t.Errorf("call %d headers %v, want traceparent %s and content-type", i, c.headers, testTP)
		}
		var env struct {
			ID string `json:"id"`
		}
		if err := json.Unmarshal(c.value, &env); err != nil || env.ID != rowID {
			t.Errorf("call %d value envelope id %q (err %v), want row id %s", i, env.ID, err, rowID)
		}
		i++
	}
	if i != 5 {
		t.Fatalf("rows read = %d", i)
	}
	if n := scalar(t, pool, "SELECT count(*) FROM outbox WHERE published_at IS NULL"); n != 0 {
		t.Fatalf("%d rows still pending", n)
	}
}

func TestFailureOnRowThreeStopsBatchAndLaterRunPublishesTheRest(t *testing.T) {
	pool := testdb.New(t)
	aggs := seedRows(t, pool, 5)
	pub := &fakePublisher{hook: func(n int) error {
		if n == 3 {
			return kerr.MessageTooLarge
		}
		return nil
	}}
	r := NewRelay(pool, pub, "jobs.events", 0)
	ctx := context.Background()

	n, err := r.RunOnce(ctx)
	if err == nil || n != 2 {
		t.Fatalf("first RunOnce = %d, %v; want 2 and an error", n, err)
	}
	if got := scalar(t, pool, "SELECT count(*) FROM outbox WHERE published_at IS NOT NULL"); got != 2 {
		t.Fatalf("published after the failure = %d, want 2", got)
	}
	if got := scalar(t, pool, "SELECT attempts FROM outbox ORDER BY seq OFFSET 2 LIMIT 1"); got != 1 {
		t.Fatalf("attempts on row 3 = %d, want 1", got)
	}
	if got := scalar(t, pool, "SELECT count(*) FROM outbox WHERE seq > (SELECT min(seq) + 2 FROM outbox) AND published_at IS NULL AND attempts = 0"); got != 2 {
		t.Fatalf("rows 4-5 not pending with attempts 0: %d", got)
	}

	n, err = r.RunOnce(ctx)
	if err != nil || n != 3 {
		t.Fatalf("second RunOnce = %d, %v; want 3, nil", n, err)
	}
	calls := pub.snapshot()
	if len(calls) != 6 {
		t.Fatalf("publish calls = %d, want 6 (3 in the first run, 3 in the second)", len(calls))
	}
	for i, want := range aggs[2:] {
		if calls[3+i].key != want.String() {
			t.Fatalf("second run publish %d key %s, want %s", i, calls[3+i].key, want)
		}
	}
	if got := scalar(t, pool, "SELECT count(*) FROM outbox WHERE published_at IS NULL"); got != 0 {
		t.Fatalf("%d rows still pending after the second run", got)
	}
}

func TestSystemicErrorsNeverCountAttemptsAndCallReset(t *testing.T) {
	pool := testdb.New(t)
	seedRows(t, pool, 1)
	pub := &fakePublisher{hook: func(int) error { return kerr.UnknownTopicOrPartition }}
	r := NewRelay(pool, pub, "jobs.events", 0)
	for i := 0; i < 30; i++ {
		if _, err := r.RunOnce(context.Background()); err == nil {
			t.Fatalf("run %d: no error for a systemic failure", i)
		}
	}
	if got := scalar(t, pool, "SELECT attempts FROM outbox"); got != 0 {
		t.Fatalf("attempts = %d after 30 systemic errors, want 0", got)
	}
	if got := scalar(t, pool, "SELECT count(*) FROM outbox WHERE last_error IS NOT NULL"); got != 1 {
		t.Fatalf("last_error not recorded on the failing row")
	}
	if got := pub.resetCount(); got != 30 {
		t.Fatalf("Reset calls = %d, want 30", got)
	}
}

func TestPerRecordErrorsCountAttempts(t *testing.T) {
	pool := testdb.New(t)
	seedRows(t, pool, 1)
	pub := &fakePublisher{hook: func(int) error { return kerr.InvalidRecord }}
	r := NewRelay(pool, pub, "jobs.events", 0)
	for i := 0; i < 3; i++ {
		if _, err := r.RunOnce(context.Background()); err == nil {
			t.Fatalf("run %d: no error for a per-record failure", i)
		}
	}
	if got := scalar(t, pool, "SELECT attempts FROM outbox"); got != 3 {
		t.Fatalf("attempts = %d after 3 per-record errors, want 3", got)
	}
	if got := pub.resetCount(); got != 0 {
		t.Fatalf("Reset calls = %d for per-record errors, want 0", got)
	}
}

func TestSecondRelayNeverOverlapsAndNeverDuplicates(t *testing.T) {
	pool := testdb.New(t)
	seedRows(t, pool, 5)
	entered := make(chan struct{})
	release := make(chan struct{})
	var once sync.Once
	first := &fakePublisher{hook: func(int) error {
		once.Do(func() { close(entered) })
		<-release
		return nil
	}}
	second := &fakePublisher{}
	ctx := context.Background()

	type result struct {
		n   int
		err error
	}
	done := make(chan result, 1)
	go func() {
		n, err := NewRelay(pool, first, "jobs.events", 0).RunOnce(ctx)
		done <- result{n, err}
	}()
	select {
	case <-entered:
	case <-time.After(10 * time.Second):
		t.Fatal("first relay never reached the publisher")
	}

	n, err := NewRelay(pool, second, "jobs.events", 0).RunOnce(ctx)
	if err != nil || n != 0 {
		t.Fatalf("second relay while the first holds the lock = %d, %v; want 0, nil", n, err)
	}
	if len(second.snapshot()) != 0 {
		t.Fatal("second relay published while the first held the lock")
	}

	close(release)
	res := <-done
	if res.err != nil || res.n != 5 {
		t.Fatalf("first relay = %d, %v; want 5, nil", res.n, res.err)
	}
	if n, err := NewRelay(pool, second, "jobs.events", 0).RunOnce(ctx); err != nil || n != 0 {
		t.Fatalf("relay after the batch = %d, %v; want 0, nil", n, err)
	}
	seen := map[string]bool{}
	for _, c := range first.snapshot() {
		if seen[c.key] {
			t.Fatalf("key %s published twice", c.key)
		}
		seen[c.key] = true
	}
	if len(seen) != 5 || len(second.snapshot()) != 0 {
		t.Fatalf("published %d distinct rows, second relay %d publishes; want 5 and 0", len(seen), len(second.snapshot()))
	}
}

func TestStopWaitsForTheInFlightBatch(t *testing.T) {
	pool := testdb.New(t)
	seedRows(t, pool, 2)
	entered := make(chan struct{})
	release := make(chan struct{})
	var once sync.Once
	pub := &fakePublisher{hook: func(int) error {
		once.Do(func() { close(entered) })
		<-release
		return nil
	}}
	r := NewRelay(pool, pub, "jobs.events", 0)
	r.Start(context.Background())
	select {
	case <-entered:
	case <-time.After(10 * time.Second):
		t.Fatal("relay never reached the publisher")
	}
	if !r.Alive() {
		t.Fatal("relay not alive while running")
	}
	go func() {
		time.Sleep(200 * time.Millisecond)
		close(release)
	}()
	if !r.Stop(context.Background(), 10*time.Second) {
		t.Fatal("Stop did not return within 10 s")
	}
	if r.Alive() {
		t.Fatal("relay alive after Stop")
	}
	if got := scalar(t, pool, "SELECT count(*) FROM outbox WHERE published_at IS NOT NULL"); got != 2 {
		t.Fatalf("Stop returned before the in-flight batch was committed: %d published, want 2", got)
	}
}

func TestRealPublisherSystemicErrorKeepsAttemptsAtZero(t *testing.T) {
	pool := testdb.New(t)
	seedRows(t, pool, 1)
	pub, err := NewKafkaPublisher("127.0.0.1:1")
	if err != nil {
		t.Fatal(err)
	}
	defer pub.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	n, err := NewRelay(pool, pub, "jobs.events", 0).RunOnce(ctx)
	if err == nil || n != 0 {
		t.Fatalf("RunOnce against a dead broker = %d, %v; want 0 and an error", n, err)
	}
	if isPerRecord(err) {
		t.Fatalf("a dead broker was classified per-record: %v", err)
	}
	if got := scalar(t, pool, "SELECT attempts FROM outbox"); got != 0 {
		t.Fatalf("attempts = %d after a dead broker, want 0", got)
	}
	if got := scalar(t, pool, "SELECT count(*) FROM outbox WHERE last_error IS NOT NULL"); got != 1 {
		t.Fatal("last_error not recorded")
	}
}
