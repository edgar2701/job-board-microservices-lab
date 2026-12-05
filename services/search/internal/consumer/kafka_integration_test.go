//go:build integration

package consumer

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/twmb/franz-go/pkg/kadm"
	"github.com/twmb/franz-go/pkg/kgo"

	"jobboard/search/internal/index"
	"jobboard/search/internal/testdb"
)

// kafkaBrokers returns the brokers of KAFKA_BOOTSTRAP_SERVERS. Without them the test skips out loud, or fails when
// SEARCH_KAFKA_IT_REQUIRED=1. The value is never printed.
func kafkaBrokers(t *testing.T) []string {
	t.Helper()
	raw := strings.TrimSpace(os.Getenv("KAFKA_BOOTSTRAP_SERVERS"))
	if raw == "" {
		if os.Getenv("SEARCH_KAFKA_IT_REQUIRED") == "1" {
			t.Fatal("KAFKA_BOOTSTRAP_SERVERS is not set and SEARCH_KAFKA_IT_REQUIRED=1")
		}
		// Printed to stderr as well, so the skip is loud without `go test -v`.
		fmt.Fprintln(os.Stderr, "SKIP: KAFKA_BOOTSTRAP_SERVERS is not set; Kafka integration test not run")
		t.Skip("SKIP: KAFKA_BOOTSTRAP_SERVERS is not set; Kafka integration test not run")
	}
	return strings.Split(raw, ",")
}

// itEnv is one pair of unique topics and one group per test (never jobs.events). Everything is removed in t.Cleanup.
type itEnv struct {
	brokers []string
	in, dlq string
	group   string
	cl      *kgo.Client
	adm     *kadm.Client
}

func newItEnv(t *testing.T) itEnv {
	t.Helper()
	brokers := kafkaBrokers(t)
	b := make([]byte, 6)
	if _, err := rand.Read(b); err != nil {
		t.Fatal(err)
	}
	suffix := hex.EncodeToString(b)
	env := itEnv{
		brokers: brokers,
		in:      "search.it." + suffix,
		dlq:     "search.it." + suffix + ".dlq",
		group:   "search-it-group-" + suffix,
	}
	cl, err := kgo.NewClient(kgo.SeedBrokers(brokers...))
	if err != nil {
		t.Fatalf("kafka client: %v", err)
	}
	t.Cleanup(cl.Close)
	env.cl = cl
	env.adm = kadm.NewClient(cl)

	// Registered BEFORE the topics exist, so a failure while creating the second topic still removes the first.
	// Best effort and silent: the fuller cleanup registered below runs first and reports real errors.
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
		defer cancel()
		_, _ = env.adm.DeleteTopics(ctx, env.in, env.dlq)
	})

	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	for _, topic := range []string{env.in, env.dlq} {
		if _, err := env.adm.CreateTopic(ctx, 1, 1, nil, topic); err != nil {
			t.Fatalf("create test topic: %v", err)
		}
	}
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
		defer cancel()
		resp, err := env.adm.DeleteTopics(ctx, env.in, env.dlq)
		if err != nil {
			t.Errorf("delete test topics: %v", err)
		}
		for _, r := range resp {
			if r.Err != nil {
				t.Errorf("delete test topic: %v", r.Err)
			}
		}
		groups, err := env.adm.DeleteGroups(ctx, env.group)
		if err != nil {
			t.Logf("delete test group: %v", err)
		}
		for _, g := range groups {
			if g.Err != nil {
				t.Logf("delete test group: %v", g.Err)
			}
		}
	})
	return env
}

// produce writes the records in order (one partition, so offsets are 0, 1, ...) and returns them with their offsets.
func (e itEnv) produce(t *testing.T, recs ...*kgo.Record) []*kgo.Record {
	t.Helper()
	for _, r := range recs {
		r.Topic = e.in
	}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	if err := e.cl.ProduceSync(ctx, recs...).FirstErr(); err != nil {
		t.Fatalf("produce to test topic: %v", err)
	}
	return recs
}

// startConsumer runs New and Run on the test topics. The returned stop is idempotent: it cancels, waits for Run to
// return and closes the client. It also runs in t.Cleanup.
func (e itEnv) startConsumer(t *testing.T, process func(context.Context, *kgo.Record) error) func() {
	t.Helper()
	cons, err := New(RunConfig{
		Brokers:  e.brokers,
		Topic:    e.in,
		DLQTopic: e.dlq,
		Group:    e.group,
		Process:  process,
	})
	if err != nil {
		t.Fatalf("New: %v", err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- cons.Run(ctx) }()
	var once sync.Once
	stop := func() {
		once.Do(func() {
			cancel()
			select {
			case err := <-done:
				if err != nil {
					t.Errorf("Run: %v", err)
				}
			case <-time.After(15 * time.Second):
				t.Error("consumer did not stop within 15 s of cancel")
			}
			cons.Close()
		})
	}
	t.Cleanup(stop)
	return stop
}

// readDLQ reads jobs.events.dlq from the start until want records arrive, then polls briefly for extras.
func (e itEnv) readDLQ(t *testing.T, want int) []*kgo.Record {
	t.Helper()
	cl, err := kgo.NewClient(
		kgo.SeedBrokers(e.brokers...),
		kgo.ConsumeTopics(e.dlq),
		kgo.ConsumeResetOffset(kgo.NewOffset().AtStart()),
	)
	if err != nil {
		t.Fatalf("dlq reader: %v", err)
	}
	defer cl.Close()
	var got []*kgo.Record
	deadline := time.Now().Add(60 * time.Second)
	for len(got) < want && time.Now().Before(deadline) {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		fetches := cl.PollFetches(ctx)
		cancel()
		fetches.EachRecord(func(r *kgo.Record) { got = append(got, r) })
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	cl.PollFetches(ctx).EachRecord(func(r *kgo.Record) { got = append(got, r) })
	return got
}

// committed returns the group's committed offset on the input topic partition 0, or -1 when there is none.
func (e itEnv) committed(t *testing.T) int64 {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	offsets, err := e.adm.FetchOffsets(ctx, e.group)
	if err != nil {
		return -1
	}
	o, ok := offsets.Lookup(e.in, 0)
	if !ok || o.Err != nil {
		return -1
	}
	return o.At
}

func atoi(t *testing.T, s string) int {
	t.Helper()
	n, err := strconv.Atoi(s)
	if err != nil {
		t.Fatalf("header is not an integer: %v", err)
	}
	return n
}

func waitUntil(t *testing.T, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(60 * time.Second)
	for !cond() {
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for %s", what)
		}
		time.Sleep(200 * time.Millisecond)
	}
}

func indexedRows(t *testing.T, pool *pgxpool.Pool, jobID uuid.UUID) int {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	var n int
	if err := pool.QueryRow(ctx, "SELECT count(*) FROM search_jobs WHERE id = $1", jobID).Scan(&n); err != nil {
		t.Fatalf("count search_jobs: %v", err)
	}
	return n
}

// jobEventBytes is a valid jobs.events value for a job snapshot with the given type and version.
func jobEventBytes(t *testing.T, typ string, version int, jobID uuid.UUID) []byte {
	t.Helper()
	ev := map[string]any{
		"id":          uuid.NewString(),
		"type":        typ,
		"version":     version,
		"occurred_at": "2026-11-27T10:00:00Z",
		"trace_id":    nil,
		"data": map[string]any{
			"id":          jobID.String(),
			"owner_id":    ownerID,
			"title":       "Backend engineer",
			"description": "Go and Postgres",
			"company":     "Acme",
			"location":    "Remote",
			"status":      "open",
			"created_at":  "2026-11-27T10:00:00Z",
			"closed_at":   nil,
		},
	}
	b, err := json.Marshal(ev)
	if err != nil {
		t.Fatal(err)
	}
	return b
}

// TestKafkaPoisonGoesToDLQAndDoesNotBlock: three poison records (junk bytes, key differs from data.id, version 2)
// reach the DLQ with exactly the five headers and their original bytes, and the valid record after them is indexed.
func TestKafkaPoisonGoesToDLQAndDoesNotBlock(t *testing.T) {
	env := newItEnv(t)
	pool := testdb.New(t)
	proc := &Processor{Pool: pool, Store: index.NewStore(pool)}

	validJob := uuid.New()
	otherJob := uuid.New()
	recs := env.produce(t,
		&kgo.Record{Key: []byte(uuid.NewString()), Value: []byte{0xff, 0xfe, 0x7b, 0x00, 0x22}},
		&kgo.Record{Key: []byte(otherJob.String()), Value: jobEventBytes(t, typeCreated, 1, validJob)},
		&kgo.Record{Key: []byte(validJob.String()), Value: jobEventBytes(t, typeCreated, 2, validJob)},
		&kgo.Record{Key: []byte(validJob.String()), Value: jobEventBytes(t, typeCreated, 1, validJob)},
	)
	byOffset := map[int64]*kgo.Record{}
	for _, r := range recs {
		byOffset[r.Offset] = r
	}

	stop := env.startConsumer(t, func(ctx context.Context, rec *kgo.Record) error {
		return proc.Process(ctx, rec.Key, rec.Value)
	})

	dlq := env.readDLQ(t, 3)
	if len(dlq) != 3 {
		t.Fatalf("DLQ records = %d, want 3", len(dlq))
	}
	wantKeys := []string{"x-original-topic", "x-original-partition", "x-original-offset", "x-error", "x-attempts"}
	for _, r := range dlq {
		if r.Topic != env.dlq {
			t.Errorf("DLQ record topic = %q", r.Topic)
		}
		var keys []string
		values := map[string]string{}
		for _, h := range r.Headers {
			keys = append(keys, h.Key)
			values[h.Key] = string(h.Value)
		}
		if strings.Join(keys, ",") != strings.Join(wantKeys, ",") {
			t.Fatalf("DLQ headers = %v, want exactly %v", keys, wantKeys)
		}
		if values["x-original-topic"] != env.in || values["x-error"] != "PoisonError" || values["x-attempts"] != "1" {
			t.Errorf("DLQ headers = %v", values)
		}
		orig := byOffset[int64(atoi(t, values["x-original-offset"]))]
		if orig == nil || !bytes.Equal(r.Key, orig.Key) || !bytes.Equal(r.Value, orig.Value) {
			t.Errorf("DLQ record does not carry the original bytes of offset %s", values["x-original-offset"])
		}
	}

	waitUntil(t, "the valid record to be indexed", func() bool { return indexedRows(t, pool, validJob) == 1 })
	waitUntil(t, "the group offset to pass the four records", func() bool { return env.committed(t) == 4 })
	stop()
}

// TestKafkaCommitOnlyAfterTransaction: a record that fails once is retried, and the group offset moves to offset+1
// only after its transaction committed.
func TestKafkaCommitOnlyAfterTransaction(t *testing.T) {
	env := newItEnv(t)
	pool := testdb.New(t)
	proc := &Processor{Pool: pool, Store: index.NewStore(pool)}

	job := uuid.New()
	recs := env.produce(t, &kgo.Record{Key: []byte(job.String()), Value: jobEventBytes(t, typeCreated, 1, job)})
	offset := recs[0].Offset

	var calls atomic.Int32
	stop := env.startConsumer(t, func(ctx context.Context, rec *kgo.Record) error {
		if calls.Add(1) == 1 {
			return errors.New("transient failure injected by the test")
		}
		// Second attempt, BEFORE the transaction: the offset must not have moved yet (a premature commit would show here
		// instead of depending on when the poll after the fact happens to run).
		if got := env.committed(t); got >= offset+1 {
			t.Errorf("group offset moved to %d before the transaction committed", got)
		}
		return proc.Process(ctx, rec.Key, rec.Value)
	})

	waitUntil(t, "the group offset to move", func() bool { return env.committed(t) == offset+1 })
	if n := indexedRows(t, pool, job); n != 1 {
		t.Fatalf("offset committed while the row was not indexed (rows = %d)", n)
	}
	stop()
	if n := calls.Load(); n != 2 {
		t.Fatalf("Process calls = %d, want 2 (one failure, one success)", n)
	}
}
