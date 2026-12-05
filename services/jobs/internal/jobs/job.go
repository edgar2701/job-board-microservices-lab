// Package jobs holds the job model, validation, the Postgres store and the HTTP routes of the Jobs service.
package jobs

import (
	"errors"
	"strings"
	"time"

	"github.com/google/uuid"
)

const (
	statusOpen   = "open"
	statusClosed = "closed"
)

var (
	// ErrNotFound means no job has the requested id.
	ErrNotFound = errors.New("job not found")
	// ErrForbidden means the caller is not the owner of the job.
	ErrForbidden = errors.New("not the owner of this job")
)

// Job is the stored job and its JSON form.
type Job struct {
	ID          uuid.UUID  `json:"id"`
	OwnerID     uuid.UUID  `json:"owner_id"`
	Title       string     `json:"title"`
	Description string     `json:"description"`
	Company     string     `json:"company"`
	Location    string     `json:"location"`
	Status      string     `json:"status"`
	CreatedAt   time.Time  `json:"created_at"`
	ClosedAt    *time.Time `json:"closed_at"`
}

// CreateInput is the body of POST /.
type CreateInput struct {
	Title       string `json:"title"`
	Description string `json:"description"`
	Company     string `json:"company"`
	Location    string `json:"location"`
}

// Trimmed returns the input with surrounding whitespace removed from every field.
func (in CreateInput) Trimmed() CreateInput {
	return CreateInput{
		Title:       strings.TrimSpace(in.Title),
		Description: strings.TrimSpace(in.Description),
		Company:     strings.TrimSpace(in.Company),
		Location:    strings.TrimSpace(in.Location),
	}
}
