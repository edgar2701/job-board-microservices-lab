//go:build integration

package jobs

import (
	"context"
	"net/http"
	"testing"
)

// outboxCount counts outbox rows matching the where clause (no arguments).
func (e *env) outboxCount(where string) int {
	e.t.Helper()
	q := "SELECT count(*) FROM outbox"
	if where != "" {
		q += " WHERE " + where
	}
	return e.count(q)
}

func TestCreateWritesOneJobCreatedRowWithEnvelope(t *testing.T) {
	e := newEnv(t)
	j := e.create("Outbox job")
	if n := e.outboxCount(""); n != 1 {
		t.Fatalf("outbox rows = %d, want 1", n)
	}
	var id, aggregate, typ, envID, payloadType, version, dataID, dataTitle string
	var traceparent *string
	err := e.pool.QueryRow(context.Background(),
		`SELECT id::text, aggregate_id::text, type, traceparent,
		        payload->>'id', payload->>'type', payload->>'version', payload->'data'->>'id', payload->'data'->>'title'
		   FROM outbox`).Scan(&id, &aggregate, &typ, &traceparent, &envID, &payloadType, &version, &dataID, &dataTitle)
	if err != nil {
		t.Fatal(err)
	}
	if aggregate != j.ID.String() || typ != "job.created" || payloadType != "job.created" {
		t.Errorf("row aggregate %s type %s payload type %s, want job %s and job.created", aggregate, typ, payloadType, j.ID)
	}
	if id != envID {
		t.Errorf("envelope id %s != outbox id %s", envID, id)
	}
	if dataID != j.ID.String() {
		t.Errorf("envelope data id %s, want the job id %s", dataID, j.ID)
	}
	if version != "1" {
		t.Errorf("envelope version %s, want 1", version)
	}
	if dataTitle != "Outbox job" {
		t.Errorf("envelope data title %q", dataTitle)
	}
	if traceparent != nil {
		t.Errorf("traceparent %q stored without a span context, want NULL", *traceparent)
	}
}

func TestCloseWritesOneJobClosedRowAndNoRowForARepeat(t *testing.T) {
	e := newEnv(t)
	j := e.create("Closing")
	first := e.asRecruiter("POST", "/"+j.ID.String()+"/close", "")
	if first.Code != http.StatusOK {
		t.Fatalf("first close: %d %s", first.Code, first.Body.String())
	}
	second := e.asRecruiter("POST", "/"+j.ID.String()+"/close", "")
	if second.Code != http.StatusOK {
		t.Fatalf("second close: %d %s", second.Code, second.Body.String())
	}
	var a, b Job
	mustJSON(t, first, &a)
	mustJSON(t, second, &b)
	if a.ClosedAt == nil || b.ClosedAt == nil || !a.ClosedAt.Equal(*b.ClosedAt) {
		t.Errorf("closed_at changed by the repeat: %v then %v", a.ClosedAt, b.ClosedAt)
	}
	if n := e.outboxCount("type = 'job.closed' AND aggregate_id = '" + j.ID.String() + "'"); n != 1 {
		t.Fatalf("job.closed rows = %d, want exactly 1", n)
	}
	if n := e.outboxCount(""); n != 2 {
		t.Fatalf("outbox rows = %d, want 2 (created and closed)", n)
	}
}

func TestForbiddenAndUnknownWritesNoOutboxRow(t *testing.T) {
	e := newEnv(t)
	j := e.create("Owned")
	path := "/" + j.ID.String() + "/close"

	rec := e.do("POST", path, token(t, otherRecID, "recruiter"), "")
	assertProblem(t, rec, http.StatusForbidden)
	rec = e.asCandidate("POST", path, "")
	assertProblem(t, rec, http.StatusForbidden)
	rec = e.asRecruiter("POST", "/11111111-2222-4333-8444-000000000000/close", "")
	assertProblem(t, rec, http.StatusNotFound)
	rec = e.asCandidate("POST", "/", validBody)
	assertProblem(t, rec, http.StatusForbidden)

	if n := e.outboxCount(""); n != 1 {
		t.Fatalf("outbox rows = %d after refused writes, want 1 (the create only)", n)
	}
	if n := e.count("SELECT count(*) FROM jobs WHERE status = 'closed'"); n != 0 {
		t.Fatalf("refused close changed a job")
	}
}

func TestFailingOutboxInsertLeavesNoJobOnCreate(t *testing.T) {
	e := newEnv(t)
	if _, err := e.pool.Exec(context.Background(), "DROP TABLE outbox"); err != nil {
		t.Fatal(err)
	}
	rec := e.asRecruiter("POST", "/", validBody)
	assertProblem(t, rec, http.StatusInternalServerError)
	if n := e.count("SELECT count(*) FROM jobs"); n != 0 {
		t.Fatalf("create with a failing outbox stored %d jobs, want 0", n)
	}
}

func TestFailingOutboxInsertLeavesJobOpenOnClose(t *testing.T) {
	e := newEnv(t)
	j := e.create("Stays open")
	if _, err := e.pool.Exec(context.Background(), "DROP TABLE outbox"); err != nil {
		t.Fatal(err)
	}
	rec := e.asRecruiter("POST", "/"+j.ID.String()+"/close", "")
	assertProblem(t, rec, http.StatusInternalServerError)
	if n := e.count("SELECT count(*) FROM jobs WHERE id = $1 AND status = 'open' AND closed_at IS NULL", j.ID); n != 1 {
		t.Fatalf("close with a failing outbox changed the job")
	}
}
