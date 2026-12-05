//go:build integration

package jobs

import (
	"encoding/json"
	"fmt"
	"net/http"
	"sort"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"
)

const validBody = `{"title":"Backend engineer","description":"Build the API.","company":"Acme","location":"Remote"}`

func TestCreateByRecruiterReturns201(t *testing.T) {
	e := newEnv(t)
	rec := e.asRecruiter("POST", "/", validBody)
	if rec.Code != http.StatusCreated {
		t.Fatalf("status %d body %s", rec.Code, rec.Body.String())
	}
	var j Job
	mustJSON(t, rec, &j)
	if j.ID == uuid.Nil {
		t.Fatalf("id is nil")
	}
	if j.OwnerID != recruiterID {
		t.Errorf("owner_id = %v, want the token sub %v", j.OwnerID, recruiterID)
	}
	if j.Status != "open" || j.ClosedAt != nil {
		t.Errorf("status %q closed_at %v, want open and null", j.Status, j.ClosedAt)
	}
	if j.Title != "Backend engineer" || j.Company != "Acme" || j.Location != "Remote" || j.Description != "Build the API." {
		t.Errorf("fields not stored as sent: %+v", j)
	}
	if j.CreatedAt.IsZero() {
		t.Errorf("created_at missing")
	}
	// JSON field names are part of the contract.
	var raw map[string]any
	mustJSON(t, rec, &raw)
	for _, k := range []string{"id", "owner_id", "title", "description", "company", "location", "status", "created_at", "closed_at"} {
		if _, ok := raw[k]; !ok {
			t.Errorf("response lacks field %q", k)
		}
	}
}

func TestCandidateCannotCreateAndNothingIsStored(t *testing.T) {
	e := newEnv(t)
	rec := e.asCandidate("POST", "/", validBody)
	assertProblem(t, rec, http.StatusForbidden)
	if n := e.count("SELECT count(*) FROM jobs"); n != 0 {
		t.Fatalf("candidate create stored %d rows", n)
	}
}

func TestCreateAuthenticationFirst(t *testing.T) {
	e := newEnv(t)
	rec := e.do("POST", "/", "", validBody)
	assertProblem(t, rec, http.StatusUnauthorized)
	if rec.Header().Get("WWW-Authenticate") != "Bearer" {
		t.Errorf("WWW-Authenticate = %q", rec.Header().Get("WWW-Authenticate"))
	}
	// A candidate with a body the validator would reject gets 403, not 400: role comes before the body.
	rec = e.asCandidate("POST", "/", `{"title":""}`)
	assertProblem(t, rec, http.StatusForbidden)
}

func TestCreateValidationIsProblem400NeverFiveHundred(t *testing.T) {
	e := newEnv(t)
	cases := map[string]string{
		"empty title":        `{"title":"","description":"d","company":"c","location":"l"}`,
		"NUL in title":       `{"title":"a\u0000b","description":"d","company":"c","location":"l"}`,
		"BEL in company":     `{"title":"t","description":"d","company":"c\u0007","location":"l"}`,
		"newline in title":   `{"title":"a\nb","description":"d","company":"c","location":"l"}`,
		"NUL in description": `{"title":"t","description":"a\u0000b","company":"c","location":"l"}`,
		"over long title":    `{"title":"` + strings.Repeat("x", 121) + `","description":"d","company":"c","location":"l"}`,
		"not json":           `{"title":`,
		"two documents":      validBody + validBody,
		"array body":         `[]`,
		"missing fields":     `{}`,
	}
	for name, body := range cases {
		t.Run(name, func(t *testing.T) {
			rec := e.asRecruiter("POST", "/", body)
			assertProblem(t, rec, http.StatusBadRequest)
		})
	}
	if n := e.count("SELECT count(*) FROM jobs"); n != 0 {
		t.Fatalf("rejected bodies stored %d rows", n)
	}
}

func TestCreateNewlineAndTabInDescriptionAccepted(t *testing.T) {
	e := newEnv(t)
	body := `{"title":"t","description":"line one\nline two\tcol","company":"c","location":"l"}`
	rec := e.asRecruiter("POST", "/", body)
	if rec.Code != http.StatusCreated {
		t.Fatalf("status %d body %s", rec.Code, rec.Body.String())
	}
}

func TestCreateTrimsBeforeStoring(t *testing.T) {
	e := newEnv(t)
	rec := e.asRecruiter("POST", "/", `{"title":"  Padded  ","description":"d","company":"c","location":"l"}`)
	var j Job
	mustJSON(t, rec, &j)
	if j.Title != "Padded" {
		t.Fatalf("title = %q, want trimmed", j.Title)
	}
}

func TestCreateIgnoresUnknownFieldsAndCapsBody(t *testing.T) {
	e := newEnv(t)
	rec := e.asRecruiter("POST", "/", `{"title":"t","description":"d","company":"c","location":"l","status":"closed","owner_id":"x"}`)
	if rec.Code != http.StatusCreated {
		t.Fatalf("status %d", rec.Code)
	}
	var j Job
	mustJSON(t, rec, &j)
	if j.Status != "open" || j.OwnerID != recruiterID {
		t.Fatalf("client set status or owner: %+v", j)
	}
	big := `{"title":"t","description":"` + strings.Repeat("d", 70<<10) + `","company":"c","location":"l"}`
	assertProblem(t, e.asRecruiter("POST", "/", big), http.StatusRequestEntityTooLarge)
}

func TestListShowsOnlyOpenJobsNewestFirst(t *testing.T) {
	e := newEnv(t)
	first := e.create("first")
	second := e.create("second")
	third := e.create("third")
	closeAs(t, e, third.ID, recruiterID)

	rec := e.asCandidate("GET", "/", "")
	if rec.Code != http.StatusOK {
		t.Fatalf("list status %d body %s", rec.Code, rec.Body.String())
	}
	var page listPage
	mustJSON(t, rec, &page)
	if len(page.Items) != 2 || page.Items[0].ID != second.ID || page.Items[1].ID != first.ID {
		t.Fatalf("list = %+v, want second then first (closed third excluded)", ids(page.Items))
	}
	if page.NextCursor != nil {
		t.Errorf("next_cursor set on the last page: %v", *page.NextCursor)
	}
}

func TestListLimitDefaultAndBounds(t *testing.T) {
	e := newEnv(t)
	for i := 0; i < 25; i++ {
		e.create(fmt.Sprintf("job %02d", i))
	}
	var page listPage
	mustJSON(t, e.asCandidate("GET", "/", ""), &page)
	if len(page.Items) != 20 || page.NextCursor == nil {
		t.Fatalf("default page: %d items, next %v; want 20 and a cursor", len(page.Items), page.NextCursor)
	}
	mustJSON(t, e.asCandidate("GET", "/?limit=100", ""), &page)
	if len(page.Items) != 25 || page.NextCursor != nil {
		t.Fatalf("limit=100: %d items, next %v; want 25 and null", len(page.Items), page.NextCursor)
	}
	for _, q := range []string{"limit=0", "limit=101", "limit=abc", "limit=", "limit=-1", "limit=1.5"} {
		assertProblem(t, e.asCandidate("GET", "/?"+q, ""), http.StatusBadRequest)
	}
}

func TestListPaginationWithTiesOnIdenticalCreatedAt(t *testing.T) {
	e := newEnv(t)
	stamp := time.Date(2026, 11, 20, 12, 0, 0, 0, time.UTC)
	// Seven rows share one created_at; ORDER BY created_at DESC, id DESC means they come out by id descending.
	tied := make([]string, 0, 7)
	for i := 0; i < 7; i++ {
		id := uuid.New()
		tied = append(tied, id.String())
		insertAt(t, e, id, stamp)
	}
	newer := uuid.New()
	insertAt(t, e, newer, stamp.Add(time.Minute))
	sort.Sort(sort.Reverse(sort.StringSlice(tied)))
	want := append([]string{newer.String()}, tied...)

	var got []string
	cursor := ""
	for pages := 0; pages < 20; pages++ {
		path := "/?limit=2"
		if cursor != "" {
			path += "&cursor=" + cursor
		}
		var page listPage
		rec := e.asCandidate("GET", path, "")
		if rec.Code != http.StatusOK {
			t.Fatalf("page %d status %d body %s", pages, rec.Code, rec.Body.String())
		}
		mustJSON(t, rec, &page)
		for _, j := range page.Items {
			got = append(got, j.ID.String())
		}
		if page.NextCursor == nil {
			break
		}
		cursor = *page.NextCursor
	}
	if strings.Join(got, ",") != strings.Join(want, ",") {
		t.Fatalf("pagination order\n got %v\nwant %v", got, want)
	}
}

func TestListTamperedAndForeignCursorsAreBadRequest(t *testing.T) {
	e := newEnv(t)
	e.create("one")
	e.create("two")
	var page listPage
	mustJSON(t, e.asCandidate("GET", "/?limit=1", ""), &page)
	if page.NextCursor == nil {
		t.Fatal("no cursor to tamper with")
	}
	good := *page.NextCursor
	tampered := []string{
		"garbage",
		good + "A",
		good[:len(good)-3],
		"%%%",
		"AAAA",
	}
	for _, c := range tampered {
		assertProblem(t, e.asCandidate("GET", "/?limit=1&cursor="+c, ""), http.StatusBadRequest)
	}
	for _, c := range []string{"", "not-a-cursor"} {
		assertProblem(t, e.asCandidate("GET", "/?cursor="+c, ""), http.StatusBadRequest)
	}
}

func TestGetOpenClosedUnknownAndMalformed(t *testing.T) {
	e := newEnv(t)
	open := e.create("open one")
	closed := e.create("closed one")
	closeAs(t, e, closed.ID, recruiterID)

	for _, j := range []Job{open, closed} {
		rec := e.asCandidate("GET", "/"+j.ID.String(), "")
		if rec.Code != http.StatusOK {
			t.Fatalf("get %s: status %d", j.ID, rec.Code)
		}
	}
	var got Job
	mustJSON(t, e.asCandidate("GET", "/"+closed.ID.String(), ""), &got)
	if got.Status != "closed" || got.ClosedAt == nil {
		t.Fatalf("closed job via GET: %+v", got)
	}
	assertProblem(t, e.asCandidate("GET", "/"+uuid.NewString(), ""), http.StatusNotFound)
	for _, bad := range []string{"not-a-uuid", "7B1F3C2E-4D5A-4E6F-8A9B-0C1D2E3F4A5B", "urn:uuid:" + open.ID.String()} {
		assertProblem(t, e.asCandidate("GET", "/"+bad, ""), http.StatusBadRequest)
	}
	assertProblem(t, e.do("GET", "/"+open.ID.String(), "", ""), http.StatusUnauthorized)
}

func TestCloseByOwnerIsIdempotentAndKeepsClosedAt(t *testing.T) {
	e := newEnv(t)
	j := e.create("to close")
	rec := e.asRecruiter("POST", "/"+j.ID.String()+"/close", "")
	if rec.Code != http.StatusOK {
		t.Fatalf("close status %d body %s", rec.Code, rec.Body.String())
	}
	var first Job
	mustJSON(t, rec, &first)
	if first.Status != "closed" || first.ClosedAt == nil {
		t.Fatalf("closed job: %+v", first)
	}
	rec = e.asRecruiter("POST", "/"+j.ID.String()+"/close", "")
	if rec.Code != http.StatusOK {
		t.Fatalf("second close status %d", rec.Code)
	}
	var second Job
	mustJSON(t, rec, &second)
	if !second.ClosedAt.Equal(*first.ClosedAt) {
		t.Fatalf("closed_at moved on second close: %v -> %v", *first.ClosedAt, *second.ClosedAt)
	}
}

func TestCloseForbiddenLeavesJobUnchanged(t *testing.T) {
	e := newEnv(t)
	j := e.create("mine")
	assertProblem(t, e.do("POST", "/"+j.ID.String()+"/close", token(t, otherRecID, "recruiter"), ""), http.StatusForbidden)
	assertProblem(t, e.asCandidate("POST", "/"+j.ID.String()+"/close", ""), http.StatusForbidden)
	var status string
	var closedAt *time.Time
	if err := e.pool.QueryRow(t.Context(), "SELECT status, closed_at FROM jobs WHERE id = $1", j.ID).Scan(&status, &closedAt); err != nil {
		t.Fatal(err)
	}
	if status != "open" || closedAt != nil {
		t.Fatalf("forbidden close changed the job: status %q closed_at %v", status, closedAt)
	}
}

func TestCloseUnknownAndMalformed(t *testing.T) {
	e := newEnv(t)
	assertProblem(t, e.asRecruiter("POST", "/"+uuid.NewString()+"/close", ""), http.StatusNotFound)
	assertProblem(t, e.asRecruiter("POST", "/nope/close", ""), http.StatusBadRequest)
	assertProblem(t, e.do("POST", "/"+uuid.NewString()+"/close", "", ""), http.StatusUnauthorized)
}

func TestConcurrentClosesBothSucceedWithOneStateChange(t *testing.T) {
	e := newEnv(t)
	j := e.create("race")
	const n = 4
	var wg sync.WaitGroup
	codes := make([]int, n)
	bodies := make([]Job, n)
	start := make(chan struct{})
	for i := 0; i < n; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			<-start
			rec := e.asRecruiter("POST", "/"+j.ID.String()+"/close", "")
			codes[i] = rec.Code
			_ = json.Unmarshal(rec.Body.Bytes(), &bodies[i])
		}(i)
	}
	close(start)
	wg.Wait()
	for i, c := range codes {
		if c != http.StatusOK {
			t.Fatalf("close %d: status %d", i, c)
		}
	}
	var stored time.Time
	if err := e.pool.QueryRow(t.Context(), "SELECT closed_at FROM jobs WHERE id = $1", j.ID).Scan(&stored); err != nil {
		t.Fatal(err)
	}
	for i, b := range bodies {
		if b.ClosedAt == nil || !b.ClosedAt.Equal(stored) {
			t.Fatalf("response %d closed_at %v, stored %v: the state changed more than once", i, b.ClosedAt, stored)
		}
	}
}

func TestUnknownRouteAndWrongMethodAreProblems(t *testing.T) {
	e := newEnv(t)
	rec := e.asRecruiter("GET", "/no/such/route", "")
	assertProblem(t, rec, http.StatusNotFound)
	rec = e.asRecruiter("DELETE", "/", "")
	assertProblem(t, rec, http.StatusMethodNotAllowed)
	if rec.Header().Get("Allow") == "" {
		t.Errorf("405 lacks Allow")
	}
}

// listPage mirrors the list response body.
type listPage struct {
	Items      []Job   `json:"items"`
	NextCursor *string `json:"next_cursor"`
}

func ids(jobs []Job) []string {
	out := make([]string, 0, len(jobs))
	for _, j := range jobs {
		out = append(out, j.ID.String())
	}
	return out
}

// closeAs closes a job through the store as the given recruiter (fixture helper).
func closeAs(t *testing.T, e *env, id, owner uuid.UUID) {
	t.Helper()
	rec := e.do("POST", "/"+id.String()+"/close", token(t, owner, "recruiter"), "")
	if rec.Code != http.StatusOK {
		t.Fatalf("close fixture: status %d", rec.Code)
	}
}

// insertAt writes an open job with a fixed created_at (used to build ties).
func insertAt(t *testing.T, e *env, id uuid.UUID, at time.Time) {
	t.Helper()
	_, err := e.pool.Exec(t.Context(),
		`INSERT INTO jobs (id, owner_id, title, description, company, location, created_at)
		 VALUES ($1, $2, 'tie', 'd', 'c', 'l', $3)`, id, recruiterID, at)
	if err != nil {
		t.Fatal(err)
	}
}
