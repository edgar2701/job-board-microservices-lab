package outbox

import (
	"context"
	"errors"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/twmb/franz-go/pkg/kerr"
	"github.com/twmb/franz-go/pkg/kgo"
)

// Publisher sends one record and returns once the broker has acknowledged it (or the attempt failed).
// Reset is called by the relay after a systemic failure; it is never called concurrently with Publish.
type Publisher interface {
	Publish(ctx context.Context, topic, key string, value []byte, headers map[string]string) error
	Reset()
	Close()
}

type kafkaPublisher struct {
	bootstrap string
	mu        sync.Mutex
	cl        *kgo.Client
}

// NewKafkaPublisher returns a franz-go producer: acks=all, idempotent writes (the franz-go default), 3 s request
// timeout, 8 s record delivery timeout. The client connects lazily, so a dead broker surfaces at Publish.
func NewKafkaPublisher(bootstrap string) (Publisher, error) {
	cl, err := newClient(bootstrap)
	if err != nil {
		return nil, err
	}
	return &kafkaPublisher{bootstrap: bootstrap, cl: cl}, nil
}

func newClient(bootstrap string) (*kgo.Client, error) {
	var seeds []string
	for _, s := range strings.Split(bootstrap, ",") {
		if s = strings.TrimSpace(s); s != "" {
			seeds = append(seeds, s)
		}
	}
	if len(seeds) == 0 {
		return nil, errors.New("outbox: no Kafka bootstrap servers")
	}
	cl, err := kgo.NewClient(
		kgo.SeedBrokers(seeds...),
		kgo.RequiredAcks(kgo.AllISRAcks()),
		kgo.ProduceRequestTimeout(3*time.Second),
		kgo.RecordDeliveryTimeout(8*time.Second),
	)
	if err != nil {
		return nil, errors.New("outbox: cannot create the Kafka client")
	}
	return cl, nil
}

func (p *kafkaPublisher) client() *kgo.Client {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.cl
}

func (p *kafkaPublisher) Publish(ctx context.Context, topic, key string, value []byte, headers map[string]string) error {
	rec := &kgo.Record{Topic: topic, Key: []byte(key), Value: value}
	names := make([]string, 0, len(headers))
	for k := range headers {
		names = append(names, k)
	}
	sort.Strings(names)
	for _, k := range names {
		rec.Headers = append(rec.Headers, kgo.RecordHeader{Key: k, Value: []byte(headers[k])})
	}
	return p.client().ProduceSync(ctx, rec).FirstErr()
}

// Reset replaces the client with a fresh one. If the new client cannot be built, the current one stays.
func (p *kafkaPublisher) Reset() {
	fresh, err := newClient(p.bootstrap)
	if err != nil {
		return
	}
	p.mu.Lock()
	old := p.cl
	p.cl = fresh
	p.mu.Unlock()
	old.Close()
}

func (p *kafkaPublisher) Close() {
	p.client().Close()
}

// isPerRecord reports the errors that count an attempt against the row. Everything else is systemic: it is the
// broker, the network or the producer, and the row is not at fault.
func isPerRecord(err error) bool {
	return errors.Is(err, kerr.MessageTooLarge) || errors.Is(err, kerr.InvalidRecord) || errors.Is(err, kerr.CorruptMessage)
}
