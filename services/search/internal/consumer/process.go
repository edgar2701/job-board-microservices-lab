package consumer

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"regexp"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"

	"jobboard/search/internal/index"
)

// consumerName is the processed_events consumer key of this service.
const consumerName = "search.jobs"

const (
	typeCreated = "job.created"
	typeClosed  = "job.closed"
)

var (
	uuidRe  = regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`)
	traceRe = regexp.MustCompile(`^[0-9a-f]{32}$`)
)

const insertEventSQL = `INSERT INTO processed_events (event_id, consumer) VALUES ($1, $2) ON CONFLICT DO NOTHING`

var envelopeFields = []string{"id", "type", "version", "occurred_at", "trace_id", "data"}

var dataFields = []string{"id", "owner_id", "title", "description", "company", "location", "status", "created_at", "closed_at"}

// Process applies one jobs.events record in one transaction. A nil return means the record
// was applied, skipped (unknown type) or already processed. A *PoisonError means it can never be applied.
// Any other error keeps its cause chain for Classify.
func (p *Processor) Process(ctx context.Context, key, value []byte) error {
	eventID, typ, rawData, err := parseEnvelope(value)
	if err != nil {
		return err
	}
	if typ != typeCreated && typ != typeClosed {
		return nil // skipped and acknowledged before the key check
	}
	dataID, err := dataIDOf(rawData)
	if err != nil {
		return err
	}
	if string(key) != dataID {
		return poison("record key differs from data.id")
	}
	job, err := parseData(rawData)
	if err != nil {
		return err
	}

	tx, err := p.Pool.BeginTx(ctx, pgx.TxOptions{})
	if err != nil {
		// Only the deadline of the pool acquire is an outage; a record deadline is not.
		if errors.Is(err, context.DeadlineExceeded) && ctx.Err() == nil {
			return AcquireError(err)
		}
		return fmt.Errorf("begin: %w", err)
	}
	defer func() { _ = tx.Rollback(ctx) }() // no-op after a successful commit

	if err := p.Store.Upsert(ctx, tx, job); err != nil {
		return err
	}
	tag, err := tx.Exec(ctx, insertEventSQL, eventID, consumerName)
	if err != nil {
		return fmt.Errorf("record processed event: %w", err)
	}
	if tag.RowsAffected() == 0 {
		return nil // duplicate: the deferred rollback undoes the upsert, so no row changes
	}
	if err := tx.Commit(ctx); err != nil {
		return fmt.Errorf("commit: %w", err)
	}
	return nil
}

func poison(reason string) error {
	return &PoisonError{Reason: reason}
}

// parseEnvelope checks the envelope (everything except the key and the data object) and returns the event id,
// the type and the raw data object.
func parseEnvelope(value []byte) (uuid.UUID, string, json.RawMessage, error) {
	if !utf8.Valid(value) {
		return uuid.UUID{}, "", nil, poison("value is not valid UTF-8")
	}
	top, err := jsonObject(value, "value is not one JSON object")
	if err != nil {
		return uuid.UUID{}, "", nil, err
	}
	for _, f := range envelopeFields {
		if _, ok := top[f]; !ok {
			return uuid.UUID{}, "", nil, poison("envelope field " + f + " is missing")
		}
	}
	id, ok := jsonString(top["id"])
	if !ok || !uuidRe.MatchString(id) {
		return uuid.UUID{}, "", nil, poison("envelope id is not a canonical UUID")
	}
	eventID, err := uuid.Parse(id)
	if err != nil {
		return uuid.UUID{}, "", nil, poison("envelope id is not a canonical UUID")
	}
	typ, ok := jsonString(top["type"])
	if !ok {
		return uuid.UUID{}, "", nil, poison("type is not a string")
	}
	if string(bytes.TrimSpace(top["version"])) != "1" {
		return uuid.UUID{}, "", nil, poison("version is not 1")
	}
	occurred, ok := jsonString(top["occurred_at"])
	if !ok || !isRFC3339UTC(occurred) {
		return uuid.UUID{}, "", nil, poison("occurred_at is not RFC 3339 UTC")
	}
	if trace := bytes.TrimSpace(top["trace_id"]); string(trace) != "null" {
		s, ok := jsonString(trace)
		if !ok || !traceRe.MatchString(s) {
			return uuid.UUID{}, "", nil, poison("trace_id is neither null nor 32 lowercase hex")
		}
	}
	return eventID, typ, top["data"], nil
}

// dataIDOf reads data.id for the key check.
func dataIDOf(raw json.RawMessage) (string, error) {
	d, err := jsonObject(raw, "data is not an object")
	if err != nil {
		return "", err
	}
	id, ok := jsonString(d["id"])
	if !ok || !uuidRe.MatchString(id) {
		return "", poison("data.id is not a canonical UUID")
	}
	return id, nil
}

// parseData validates the job snapshot and returns it as an index.Job.
func parseData(raw json.RawMessage) (index.Job, error) {
	d, err := jsonObject(raw, "data is not an object")
	if err != nil {
		return index.Job{}, err
	}
	for _, f := range dataFields {
		if _, ok := d[f]; !ok {
			return index.Job{}, poison("data field " + f + " is missing")
		}
	}
	id, err := dataIDOf(raw)
	if err != nil {
		return index.Job{}, err
	}
	jobID, err := uuid.Parse(id)
	if err != nil {
		return index.Job{}, poison("data.id is not a canonical UUID")
	}
	owner, ok := jsonString(d["owner_id"])
	if !ok || !uuidRe.MatchString(owner) {
		return index.Job{}, poison("owner_id is not a canonical UUID")
	}
	title, err := textField(d, "title", 120)
	if err != nil {
		return index.Job{}, err
	}
	description, err := textField(d, "description", 4000)
	if err != nil {
		return index.Job{}, err
	}
	company, err := textField(d, "company", 120)
	if err != nil {
		return index.Job{}, err
	}
	location, err := textField(d, "location", 120)
	if err != nil {
		return index.Job{}, err
	}
	status, ok := jsonString(d["status"])
	if !ok || (status != "open" && status != "closed") {
		return index.Job{}, poison("status is not open or closed")
	}
	created, err := jsonTime(d["created_at"], "created_at is not RFC 3339")
	if err != nil {
		return index.Job{}, err
	}
	var closed *time.Time
	if string(bytes.TrimSpace(d["closed_at"])) != "null" {
		t, err := jsonTime(d["closed_at"], "closed_at is neither null nor RFC 3339")
		if err != nil {
			return index.Job{}, err
		}
		closed = &t
	}
	return index.Job{
		ID:          jobID,
		Title:       title,
		Description: description,
		Company:     company,
		Location:    location,
		Status:      status,
		CreatedAt:   created,
		ClosedAt:    closed,
	}, nil
}

// jsonObject decodes a JSON object. json.Unmarshal rejects trailing bytes, so "{} x" is refused; null and arrays
// are refused because they do not decode into a non-nil map.
func jsonObject(raw []byte, reason string) (map[string]json.RawMessage, error) {
	var m map[string]json.RawMessage
	if err := json.Unmarshal(raw, &m); err != nil || m == nil {
		return nil, poison(reason)
	}
	return m, nil
}

// jsonString accepts a JSON string only (null and numbers are refused).
func jsonString(raw json.RawMessage) (string, bool) {
	raw = bytes.TrimSpace(raw)
	if len(raw) == 0 || raw[0] != '"' {
		return "", false
	}
	var s string
	if err := json.Unmarshal(raw, &s); err != nil {
		return "", false
	}
	return s, true
}

func jsonTime(raw json.RawMessage, reason string) (time.Time, error) {
	s, ok := jsonString(raw)
	if !ok {
		return time.Time{}, poison(reason)
	}
	t, err := time.Parse(time.RFC3339Nano, s)
	if err != nil {
		return time.Time{}, poison(reason)
	}
	return t, nil
}

func isRFC3339UTC(s string) bool {
	if !strings.HasSuffix(s, "Z") {
		return false
	}
	_, err := time.Parse(time.RFC3339Nano, s)
	return err == nil
}

// textField requires a JSON string of 1 to max characters (characters are runes).
func textField(d map[string]json.RawMessage, name string, max int) (string, error) {
	s, ok := jsonString(d[name])
	if n := utf8.RuneCountInString(s); !ok || n < 1 || n > max {
		return "", poison(fmt.Sprintf("%s must be 1 to %d characters", name, max))
	}
	return s, nil
}
