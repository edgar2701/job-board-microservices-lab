package consumer

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"sync/atomic"
	"time"

	"github.com/twmb/franz-go/pkg/kgo"
	"go.opentelemetry.io/otel"
	"go.opentelemetry.io/otel/propagation"
	"go.opentelemetry.io/otel/trace"
)

// Defaults of the failure policy.
var defaultRecordRetries = []time.Duration{200 * time.Millisecond, time.Second, 5 * time.Second}

const (
	defaultOutageMin = time.Second
	defaultOutageMax = 30 * time.Second
)

// RunConfig configures the jobs.events consumer. Zero values take the defaults above; Sleep is injectable so the
// tests of the failure policy do not wait.
type RunConfig struct {
	Brokers  []string
	Topic    string
	DLQTopic string
	Group    string
	// Process applies one record in one transaction (*Processor). A nil error means the record is done.
	Process       func(ctx context.Context, rec *kgo.Record) error
	Sleep         func(ctx context.Context, d time.Duration) error
	RecordRetries []time.Duration
	OutageMin     time.Duration
	OutageMax     time.Duration
}

// Consumer runs the consume loop of jobs.events.
type Consumer struct {
	cl    *kgo.Client
	h     *handler
	alive atomic.Bool
}

// New builds the consumer with the franz-go sequence. It does not connect; Run does.
func New(cfg RunConfig) (*Consumer, error) {
	if len(cfg.Brokers) == 0 || cfg.Topic == "" || cfg.DLQTopic == "" || cfg.Group == "" || cfg.Process == nil {
		return nil, errors.New("consumer: brokers, topic, DLQ topic, group and process are required")
	}
	if cfg.Sleep == nil {
		cfg.Sleep = sleepCtx
	}
	if cfg.RecordRetries == nil {
		cfg.RecordRetries = defaultRecordRetries
	}
	if cfg.OutageMin == 0 {
		cfg.OutageMin = defaultOutageMin
	}
	if cfg.OutageMax == 0 {
		cfg.OutageMax = defaultOutageMax
	}
	cl, err := kgo.NewClient(
		kgo.SeedBrokers(cfg.Brokers...),
		kgo.ConsumerGroup(cfg.Group),
		kgo.ConsumeTopics(cfg.Topic),
		kgo.ConsumeResetOffset(kgo.NewOffset().AtStart()),
		kgo.DisableAutoCommit(),
		kgo.BlockRebalanceOnPoll(),
		kgo.FetchMaxBytes(4<<20),
		kgo.FetchMaxPartitionBytes(1<<20),
		kgo.RequiredAcks(kgo.AllISRAcks()), // the DLQ publish
		kgo.WithLogger(kgoLogger{log: slog.Default()}),
	)
	if err != nil {
		return nil, fmt.Errorf("consumer: kafka client: %w", err)
	}
	return &Consumer{
		cl: cl,
		h: &handler{
			dlqTopic:      cfg.DLQTopic,
			process:       cfg.Process,
			sleep:         cfg.Sleep,
			recordRetries: cfg.RecordRetries,
			outageMin:     cfg.OutageMin,
			outageMax:     cfg.OutageMax,
			produce: func(ctx context.Context, rec *kgo.Record) error {
				return cl.ProduceSync(ctx, rec).FirstErr()
			},
			commit: func(ctx context.Context, rec *kgo.Record) error {
				return cl.CommitRecords(ctx, rec)
			},
			log: slog.Default(),
		},
	}, nil
}

// Run blocks until ctx is done and then returns nil. Fetch errors (a dead broker included) are logged and the loop
// carries on. It returns an error only when the Kafka client was closed under it.
func (c *Consumer) Run(ctx context.Context) error {
	c.alive.Store(true)
	defer c.alive.Store(false)
	for {
		fetches := c.cl.PollFetches(ctx)
		if ctx.Err() != nil {
			c.cl.AllowRebalance()
			return nil
		}
		if fetches.IsClientClosed() {
			c.cl.AllowRebalance()
			return errors.New("consumer: kafka client closed")
		}
		for _, fe := range fetches.Errors() {
			c.h.log.Warn("fetch error, the loop continues", "topic", fe.Topic, "partition", fe.Partition, "error", fe.Err.Error())
		}
		err := c.handleBatch(ctx, fetches)
		c.cl.AllowRebalance()
		if err != nil {
			return nil // shutdown while a record was waiting
		}
	}
}

// handleBatch handles the records in order. It returns an error only when ctx is done.
func (c *Consumer) handleBatch(ctx context.Context, fetches kgo.Fetches) error {
	for _, f := range fetches {
		for _, t := range f.Topics {
			for _, p := range t.Partitions {
				for _, rec := range p.Records {
					if err := c.h.handle(ctx, rec); err != nil {
						return err
					}
				}
			}
		}
	}
	return nil
}

// Alive is true while the loop runs.
func (c *Consumer) Alive() bool {
	return c.alive.Load()
}

// Close leaves the group and closes the client. Call it after Run has returned.
func (c *Consumer) Close() {
	c.cl.Close()
}

// handler applies the failure policy to one record and commits it. It is separate from Consumer so the tests
// can drive it without a broker.
type handler struct {
	dlqTopic      string
	process       func(ctx context.Context, rec *kgo.Record) error
	sleep         func(ctx context.Context, d time.Duration) error
	recordRetries []time.Duration
	outageMin     time.Duration
	outageMax     time.Duration
	produce       func(ctx context.Context, rec *kgo.Record) error
	commit        func(ctx context.Context, rec *kgo.Record) error
	log           *slog.Logger
}

// handle applies one record under a consumer span that continues its traceparent, then commits it. It returns an
// error only when ctx is done; in that case nothing is sent to the DLQ and nothing is committed (first rule).
func (h *handler) handle(ctx context.Context, rec *kgo.Record) error {
	ctx = propagation.TraceContext{}.Extract(ctx, headerCarrier(rec.Headers))
	ctx, span := otel.Tracer("search/consumer").Start(ctx, "consume jobs.events",
		trace.WithSpanKind(trace.SpanKindConsumer))
	defer span.End()

	if err := h.apply(ctx, rec); err != nil {
		return err
	}
	if err := h.commit(ctx, rec); err != nil {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		// Offsets only move forward, so the next commit covers this record too.
		h.log.Warn("commit failed; the next commit covers it", "offset", rec.Offset, "error", err.Error())
	}
	return nil
}

// apply runs the failure policy: retries for an outage without end, the DLQ at once for poison, a few retries and
// then the DLQ for any other record error. It returns an error only when ctx is done.
func (h *handler) apply(ctx context.Context, rec *kgo.Record) error {
	recordTries := 0
	outageWait := h.outageMin
	for {
		err := h.process(ctx, rec)
		if err == nil {
			return nil
		}
		if ctx.Err() != nil {
			return ctx.Err() // shutdown: no retry, no DLQ, no commit
		}
		switch Classify(err) {
		case Outage:
			h.log.Warn("database outage, retrying", "offset", rec.Offset, "wait", outageWait.String())
			if serr := h.sleep(ctx, outageWait); serr != nil {
				return serr
			}
			outageWait = nextWait(outageWait, h.outageMax)
		case Poison:
			return h.deadLetter(ctx, rec, err, 1)
		default:
			if recordTries < len(h.recordRetries) {
				if serr := h.sleep(ctx, h.recordRetries[recordTries]); serr != nil {
					return serr
				}
				recordTries++
				continue
			}
			return h.deadLetter(ctx, rec, err, recordTries+1)
		}
	}
}

// nextWait doubles a backoff up to max.
func nextWait(cur, max time.Duration) time.Duration {
	if n := 2 * cur; n < max {
		return n
	}
	return max
}

func sleepCtx(ctx context.Context, d time.Duration) error {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-t.C:
		return nil
	}
}

// headerCarrier lets the W3C propagator read the record headers. Extract only reads, so Set is a no-op.
type headerCarrier []kgo.RecordHeader

func (c headerCarrier) Get(key string) string {
	for _, h := range c {
		if h.Key == key {
			return string(h.Value)
		}
	}
	return ""
}

func (c headerCarrier) Set(string, string) {}

func (c headerCarrier) Keys() []string {
	keys := make([]string, 0, len(c))
	for _, h := range c {
		keys = append(keys, h.Key)
	}
	return keys
}
