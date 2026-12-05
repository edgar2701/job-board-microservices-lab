//go:build integration

package outbox_test

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/twmb/franz-go/pkg/kadm"
	"github.com/twmb/franz-go/pkg/kgo"
	"go.opentelemetry.io/otel/trace"

	"jobboard/jobs/internal/jobs"
	"jobboard/jobs/internal/outbox"
	"jobboard/jobs/internal/testdb"
)

// kafkaSeeds returns the dev broker from KAFKA_BOOTSTRAP_SERVERS, or skips the test loudly when the broker does not
// answer. With JOBS_KAFKA_IT_REQUIRED=1 (just jobs-test-kafka) a missing or unreachable broker fails the test.
func kafkaSeeds(t *testing.T) string {
	t.Helper()
	required := os.Getenv("JOBS_KAFKA_IT_REQUIRED") == "1"
	skip := func(format string, args ...any) {
		msg := fmt.Sprintf("SKIP outbox Kafka IT: "+format, args...)
		fmt.Fprintln(os.Stderr, msg)
		t.Skip(msg)
	}
	bs := strings.TrimSpace(os.Getenv("KAFKA_BOOTSTRAP_SERVERS"))
	if bs == "" {
		if required {
			t.Fatal("JOBS_KAFKA_IT_REQUIRED=1 but KAFKA_BOOTSTRAP_SERVERS is empty")
		}
		skip("KAFKA_BOOTSTRAP_SERVERS is not set (run just jobs-test-kafka)")
	}
	cl, err := kgo.NewClient(kgo.SeedBrokers(bs))
	if err != nil {
		t.Fatalf("kafka client: %v", err)
	}
	defer cl.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if _, err := kadm.NewClient(cl).ListBrokers(ctx); err != nil {
		if required {
			t.Fatalf("Kafka broker %s unreachable: %v", bs, err)
		}
		skip("Kafka broker %s unreachable (%v)", bs, err)
	}
	return bs
}

func randomHex(t *testing.T, n int) string {
	t.Helper()
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		t.Fatal(err)
	}
	return hex.EncodeToString(b)
}

func TestKafkaRelayPublishesJobCreatedWithStoredTraceparent(t *testing.T) {
	bs := kafkaSeeds(t)
	pool := testdb.New(t)
	ctx, cancel := context.WithTimeout(context.Background(), 90*time.Second)
	defer cancel()

	// A unique topic per run, created and deleted by this test.
	topic := "jobs.events.it." + strings.ReplaceAll(uuid.NewString(), "-", "")
	adminCl, err := kgo.NewClient(kgo.SeedBrokers(bs))
	if err != nil {
		t.Fatal(err)
	}
	adm := kadm.NewClient(adminCl)
	if _, err := adm.CreateTopic(ctx, 1, 1, nil, topic); err != nil {
		adminCl.Close()
		t.Fatalf("create topic: %v", err)
	}
	// The admin client stays open until the delete has finished; the delete error is logged, never dropped.
	t.Cleanup(func() {
		defer adminCl.Close()
		dctx, dcancel := context.WithTimeout(context.Background(), 30*time.Second)
		defer dcancel()
		resp, err := adm.DeleteTopics(dctx, topic)
		if err != nil {
			t.Logf("delete topic %s: %v", topic, err)
			return
		}
		if r, ok := resp[topic]; ok && r.Err != nil {
			t.Logf("delete topic %s: %v", topic, r.Err)
		}
	})

	// A job created under a valid, sampled span, as the request span would be.
	traceHex, spanHex := randomHex(t, 16), randomHex(t, 8)
	tid, err := trace.TraceIDFromHex(traceHex)
	if err != nil {
		t.Fatal(err)
	}
	sid, err := trace.SpanIDFromHex(spanHex)
	if err != nil {
		t.Fatal(err)
	}
	sc := trace.NewSpanContext(trace.SpanContextConfig{TraceID: tid, SpanID: sid, TraceFlags: trace.FlagsSampled})
	reqCtx := trace.ContextWithSpanContext(ctx, sc)
	job, err := jobs.NewPgStore(pool).Create(reqCtx, uuid.New(), jobs.CreateInput{
		Title: "Kafka IT job", Description: "d", Company: "c", Location: "l",
	})
	if err != nil {
		t.Fatalf("create job: %v", err)
	}

	pub, err := outbox.NewKafkaPublisher(bs)
	if err != nil {
		t.Fatal(err)
	}
	defer pub.Close()
	n, err := outbox.NewRelay(pool, pub, topic, 0).RunOnce(ctx)
	if err != nil || n != 1 {
		t.Fatalf("RunOnce = %d, %v; want 1, nil", n, err)
	}

	var rowID string
	if err := pool.QueryRow(ctx, "SELECT id::text FROM outbox").Scan(&rowID); err != nil {
		t.Fatal(err)
	}

	cons, err := kgo.NewClient(kgo.SeedBrokers(bs), kgo.ConsumeTopics(topic), kgo.ConsumeResetOffset(kgo.NewOffset().AtStart()))
	if err != nil {
		t.Fatal(err)
	}
	defer cons.Close()
	var rec *kgo.Record
	for rec == nil {
		fetches := cons.PollFetches(ctx)
		if ctx.Err() != nil {
			t.Fatal("timed out waiting for the record on the broker")
		}
		if fetches.IsClientClosed() {
			t.Fatal("consumer closed")
		}
		if recs := fetches.Records(); len(recs) > 0 {
			rec = recs[0]
		}
	}

	if string(rec.Key) != job.ID.String() {
		t.Errorf("key %q, want job id %s", rec.Key, job.ID)
	}
	wantTP := "00-" + traceHex + "-" + spanHex + "-01"
	var tps []string
	var contentType string
	for _, h := range rec.Headers {
		switch h.Key {
		case "traceparent":
			tps = append(tps, string(h.Value))
		case "content-type":
			contentType = string(h.Value)
		}
	}
	if len(tps) != 1 || tps[0] != wantTP {
		t.Errorf("traceparent headers %v, want exactly one equal to %s", tps, wantTP)
	}
	if contentType != "application/json" {
		t.Errorf("content-type %q", contentType)
	}

	var env struct {
		ID         string  `json:"id"`
		Type       string  `json:"type"`
		Version    int     `json:"version"`
		OccurredAt string  `json:"occurred_at"`
		TraceID    *string `json:"trace_id"`
		Data       struct {
			Title string `json:"title"`
		} `json:"data"`
	}
	if err := json.Unmarshal(rec.Value, &env); err != nil {
		t.Fatalf("envelope decode: %v", err)
	}
	if env.ID != rowID {
		t.Errorf("envelope id %s, want outbox id %s", env.ID, rowID)
	}
	if env.Type != "job.created" || env.Version != 1 {
		t.Errorf("type %q version %d", env.Type, env.Version)
	}
	if !strings.HasSuffix(env.OccurredAt, "Z") {
		t.Errorf("occurred_at %q does not end with Z", env.OccurredAt)
	}
	if env.Data.Title != "Kafka IT job" {
		t.Errorf("data.title %q", env.Data.Title)
	}
	if env.TraceID == nil || *env.TraceID != traceHex {
		t.Errorf("envelope trace_id %v, want %s", env.TraceID, traceHex)
	}
}
