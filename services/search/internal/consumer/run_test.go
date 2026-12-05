package consumer

import (
	"bytes"
	"context"
	"errors"
	"io"
	"log/slog"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgconn"
	"github.com/twmb/franz-go/pkg/kgo"
)

// recorder collects the side effects of handle without a broker: sleeps, DLQ records and commits.
type recorder struct {
	sleeps  []time.Duration
	dlq     []*kgo.Record
	commits int
}

// newHandler builds a handler whose sleeps, DLQ publishes and commits are recorded instead of performed.
func newHandler(process func(context.Context, *kgo.Record) error) (*handler, *recorder) {
	r := &recorder{}
	h := &handler{
		dlqTopic: "jobs.events.dlq",
		process:  process,
		sleep: func(ctx context.Context, d time.Duration) error {
			r.sleeps = append(r.sleeps, d)
			return ctx.Err()
		},
		recordRetries: []time.Duration{200 * time.Millisecond, time.Second, 5 * time.Second},
		outageMin:     time.Second,
		outageMax:     30 * time.Second,
		produce: func(_ context.Context, rec *kgo.Record) error {
			r.dlq = append(r.dlq, rec)
			return nil
		},
		commit: func(_ context.Context, _ *kgo.Record) error {
			r.commits++
			return nil
		},
		log: slog.New(slog.NewTextHandler(io.Discard, nil)),
	}
	return h, r
}

// sourceRecord is a jobs.events record with a valid key and the given value.
func sourceRecord(value []byte) *kgo.Record {
	return &kgo.Record{
		Topic:     "jobs.events",
		Partition: 0,
		Offset:    7,
		Key:       []byte("0f0f0f0f-0f0f-4f0f-8f0f-0f0f0f0f0f0f"),
		Value:     value,
	}
}

func headerValue(rec *kgo.Record, key string) (string, bool) {
	for _, h := range rec.Headers {
		if h.Key == key {
			return string(h.Value), true
		}
	}
	return "", false
}

func assertDurations(t *testing.T, got, want []time.Duration) {
	t.Helper()
	if len(got) != len(want) {
		t.Fatalf("sleeps = %v, want %v", got, want)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("sleeps = %v, want %v", got, want)
		}
	}
}

func TestRunRecordFailureRetriesThenDLQ(t *testing.T) {
	calls := 0
	h, r := newHandler(func(context.Context, *kgo.Record) error {
		calls++
		return errors.New("transient record failure")
	})
	if err := h.handle(context.Background(), sourceRecord([]byte(`{}`))); err != nil {
		t.Fatalf("handle: %v", err)
	}
	assertDurations(t, r.sleeps, []time.Duration{200 * time.Millisecond, time.Second, 5 * time.Second})
	if calls != 4 {
		t.Errorf("Process calls = %d, want 4 (one attempt and three retries)", calls)
	}
	if len(r.dlq) != 1 {
		t.Fatalf("DLQ records = %d, want 1", len(r.dlq))
	}
	if v, _ := headerValue(r.dlq[0], "x-attempts"); v != "4" {
		t.Errorf("x-attempts = %q, want 4", v)
	}
	if r.commits != 1 {
		t.Errorf("commits = %d, want 1 (after the DLQ publish)", r.commits)
	}
}

func TestRunOutageDoesNotMoveOffset(t *testing.T) {
	calls := 0
	h, r := newHandler(func(context.Context, *kgo.Record) error {
		calls++
		if calls <= 3 {
			return pgconn.ErrConnClosed
		}
		return nil
	})
	if err := h.handle(context.Background(), sourceRecord([]byte(`{}`))); err != nil {
		t.Fatalf("handle: %v", err)
	}
	assertDurations(t, r.sleeps, []time.Duration{time.Second, 2 * time.Second, 4 * time.Second})
	if calls != 4 {
		t.Errorf("Process calls = %d, want 4", calls)
	}
	if len(r.dlq) != 0 {
		t.Errorf("DLQ records = %d, want 0 during an outage", len(r.dlq))
	}
	if r.commits != 1 {
		t.Errorf("commits = %d, want exactly 1, after success", r.commits)
	}
}

func TestRunOutageBackoffDoublesToCap(t *testing.T) {
	calls := 0
	h, r := newHandler(func(context.Context, *kgo.Record) error {
		calls++
		if calls <= 7 {
			return pgconn.ErrConnClosed
		}
		return nil
	})
	if err := h.handle(context.Background(), sourceRecord([]byte(`{}`))); err != nil {
		t.Fatalf("handle: %v", err)
	}
	assertDurations(t, r.sleeps, []time.Duration{
		time.Second, 2 * time.Second, 4 * time.Second, 8 * time.Second,
		16 * time.Second, 30 * time.Second, 30 * time.Second,
	})
	if len(r.dlq) != 0 {
		t.Errorf("DLQ records = %d, want 0", len(r.dlq))
	}
}

func TestRunCancelDuringRetryLeavesDLQEmpty(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	calls := 0
	h, r := newHandler(func(context.Context, *kgo.Record) error {
		calls++
		return errors.New("transient record failure")
	})
	h.sleep = func(ctx context.Context, _ time.Duration) error {
		cancel() // shutdown arrives while the record waits for its retry
		return ctx.Err()
	}
	err := h.handle(ctx, sourceRecord([]byte(`{}`)))
	if !errors.Is(err, context.Canceled) {
		t.Fatalf("handle = %v, want context.Canceled", err)
	}
	if calls != 1 {
		t.Errorf("Process calls = %d, want 1 (no retry after shutdown)", calls)
	}
	if len(r.dlq) != 0 {
		t.Errorf("DLQ records = %d, want 0", len(r.dlq))
	}
	if r.commits != 0 {
		t.Errorf("commits = %d, want 0", r.commits)
	}
}

func TestDLQPublishFailureBlocksPartition(t *testing.T) {
	h, r := newHandler(func(context.Context, *kgo.Record) error {
		return &PoisonError{Reason: "test"}
	})
	produceCalls := 0
	h.produce = func(_ context.Context, rec *kgo.Record) error {
		produceCalls++
		if produceCalls <= 2 {
			return errors.New("broker unavailable")
		}
		r.dlq = append(r.dlq, rec)
		return nil
	}
	if err := h.handle(context.Background(), sourceRecord([]byte(`{}`))); err != nil {
		t.Fatalf("handle: %v", err)
	}
	if produceCalls != 3 {
		t.Errorf("DLQ publish calls = %d, want 3", produceCalls)
	}
	assertDurations(t, r.sleeps, []time.Duration{time.Second, 2 * time.Second})
	if len(r.dlq) != 1 || r.commits != 1 {
		t.Errorf("dlq = %d, commits = %d, want 1 and 1", len(r.dlq), r.commits)
	}
}

func TestRunPoisonGoesToDLQAtOnce(t *testing.T) {
	calls := 0
	h, r := newHandler(func(context.Context, *kgo.Record) error {
		calls++
		return &PoisonError{Reason: "test"}
	})
	if err := h.handle(context.Background(), sourceRecord([]byte("junk"))); err != nil {
		t.Fatalf("handle: %v", err)
	}
	if calls != 1 || len(r.sleeps) != 0 {
		t.Errorf("Process calls = %d, sleeps = %v; want 1 call and no sleep", calls, r.sleeps)
	}
	if len(r.dlq) != 1 {
		t.Fatalf("DLQ records = %d, want 1", len(r.dlq))
	}
	if v, _ := headerValue(r.dlq[0], "x-attempts"); v != "1" {
		t.Errorf("x-attempts = %q, want 1", v)
	}
}

func TestDLQHeadersExact(t *testing.T) {
	value := []byte{0xff, 0x00, 'j', 'u', 'n', 'k'}
	src := sourceRecord(value)
	src.Partition = 3
	src.Offset = 42
	src.Headers = []kgo.RecordHeader{{Key: "content-type", Value: []byte("application/json")}}

	h, r := newHandler(func(context.Context, *kgo.Record) error {
		return &PoisonError{Reason: "test"}
	})
	if err := h.handle(context.Background(), src); err != nil {
		t.Fatalf("handle: %v", err)
	}
	if len(r.dlq) != 1 {
		t.Fatalf("DLQ records = %d, want 1", len(r.dlq))
	}
	out := r.dlq[0]
	if out.Topic != "jobs.events.dlq" {
		t.Errorf("DLQ topic = %q", out.Topic)
	}
	if !bytes.Equal(out.Key, src.Key) || !bytes.Equal(out.Value, value) {
		t.Error("DLQ record does not carry the original key and value bytes")
	}
	wantHeaders := []kgo.RecordHeader{
		{Key: "x-original-topic", Value: []byte("jobs.events")},
		{Key: "x-original-partition", Value: []byte("3")},
		{Key: "x-original-offset", Value: []byte("42")},
		{Key: "x-error", Value: []byte("PoisonError")},
		{Key: "x-attempts", Value: []byte("1")},
	}
	assertHeaders(t, out.Headers, wantHeaders)

	// With the record's own traceparent, it is copied after the five headers and nothing else is.
	tp := "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
	src.Headers = append(src.Headers, kgo.RecordHeader{Key: "traceparent", Value: []byte(tp)})
	h, r = newHandler(func(context.Context, *kgo.Record) error {
		return &PoisonError{Reason: "test"}
	})
	if err := h.handle(context.Background(), src); err != nil {
		t.Fatalf("handle with traceparent: %v", err)
	}
	assertHeaders(t, r.dlq[0].Headers, append(wantHeaders, kgo.RecordHeader{Key: "traceparent", Value: []byte(tp)}))
}

func assertHeaders(t *testing.T, got, want []kgo.RecordHeader) {
	t.Helper()
	if len(got) != len(want) {
		t.Fatalf("headers = %d, want %d: %v", len(got), len(want), got)
	}
	for i := range want {
		if got[i].Key != want[i].Key || !bytes.Equal(got[i].Value, want[i].Value) {
			t.Fatalf("header %d = %q=%q, want %q=%q", i, got[i].Key, got[i].Value, want[i].Key, want[i].Value)
		}
	}
}

func TestRunSurvivesDeadBroker(t *testing.T) {
	cons, err := New(RunConfig{
		Brokers:  []string{"127.0.0.1:1"},
		Topic:    "jobs.events",
		DLQTopic: "jobs.events.dlq",
		Group:    "search.jobs",
		Process: func(context.Context, *kgo.Record) error {
			t.Error("Process ran without any record")
			return nil
		},
	})
	if err != nil {
		t.Fatalf("New: %v", err)
	}
	defer cons.Close()

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan error, 1)
	go func() { done <- cons.Run(ctx) }()

	time.Sleep(3 * time.Second)
	if !cons.Alive() {
		t.Fatal("Alive() = false after 3 s with a dead broker: the loop ended")
	}
	select {
	case err := <-done:
		t.Fatalf("Run returned before cancel: %v", err)
	default:
	}
	cancel()
	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("Run: %v", err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("Run did not return within 5 s of cancel")
	}
	if cons.Alive() {
		t.Error("Alive() still true after Run returned")
	}
}
