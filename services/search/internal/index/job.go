// Package index keeps the full-text index of jobs (table search_jobs) and answers the search endpoint.
package index

import (
	"time"

	"github.com/google/uuid"
)

// Job is one job snapshot, as carried by a jobs.events payload.
type Job struct {
	ID          uuid.UUID
	Title       string
	Description string
	Company     string
	Location    string
	Status      string
	CreatedAt   time.Time
	ClosedAt    *time.Time
}
