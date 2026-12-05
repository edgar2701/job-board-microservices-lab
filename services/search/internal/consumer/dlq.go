package consumer

import (
	"context"
	"errors"
	"reflect"
	"strconv"

	"github.com/twmb/franz-go/pkg/kgo"
)

// deadLetter publishes the record to the DLQ with the original bytes and exactly the headers of the failure policy: the five x-
// headers, plus the record's own traceparent when it had one. A failed publish is retried with the outage backoff
// and blocks the partition (no commit). It returns an error only when ctx is done.
func (h *handler) deadLetter(ctx context.Context, rec *kgo.Record, cause error, attempts int) error {
	headers := []kgo.RecordHeader{
		{Key: "x-original-topic", Value: []byte(rec.Topic)},
		{Key: "x-original-partition", Value: []byte(strconv.FormatInt(int64(rec.Partition), 10))},
		{Key: "x-original-offset", Value: []byte(strconv.FormatInt(rec.Offset, 10))},
		{Key: "x-error", Value: []byte(rootTypeName(cause))},
		{Key: "x-attempts", Value: []byte(strconv.Itoa(attempts))},
	}
	if tp, ok := recordHeader(rec, "traceparent"); ok {
		headers = append(headers, kgo.RecordHeader{Key: "traceparent", Value: tp})
	}
	wait := h.outageMin
	for {
		out := &kgo.Record{Topic: h.dlqTopic, Key: rec.Key, Value: rec.Value, Headers: headers}
		err := h.produce(ctx, out)
		if err == nil {
			return nil
		}
		if ctx.Err() != nil {
			return ctx.Err()
		}
		h.log.Warn("DLQ publish failed; partition blocked until it succeeds", "offset", rec.Offset, "wait", wait.String(), "error", err.Error())
		if serr := h.sleep(ctx, wait); serr != nil {
			return serr
		}
		wait = nextWait(wait, h.outageMax)
	}
}

// rootTypeName is the simple Go type name of the root cause: no package and no pointer.
func rootTypeName(err error) string {
	root := err
	for {
		next := errors.Unwrap(root)
		if next == nil {
			break
		}
		root = next
	}
	t := reflect.TypeOf(root)
	for t.Kind() == reflect.Pointer {
		t = t.Elem()
	}
	return t.Name()
}

func recordHeader(rec *kgo.Record, key string) ([]byte, bool) {
	for _, h := range rec.Headers {
		if h.Key == key {
			return h.Value, true
		}
	}
	return nil, false
}
