package jobs

import (
	"context"
	"errors"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgtype"
	"github.com/jackc/pgx/v5/pgxpool"

	"jobboard/jobs/internal/outbox"
)

// Store is the persistence contract of the handlers.
type Store interface {
	Create(ctx context.Context, ownerID uuid.UUID, in CreateInput) (Job, error)
	Get(ctx context.Context, id uuid.UUID) (Job, error)
	ListOpen(ctx context.Context, limit int, cursor *Cursor) ([]Job, *Cursor, error)
	Close(ctx context.Context, id, ownerID uuid.UUID) (Job, error)
}

// PgStore implements Store on Postgres with parameterized SQL only.
type PgStore struct {
	pool *pgxpool.Pool
}

// NewPgStore wraps the pool.
func NewPgStore(pool *pgxpool.Pool) *PgStore {
	return &PgStore{pool: pool}
}

const jobColumns = `id, owner_id, title, description, company, location, status, created_at, closed_at`

type rowScanner interface {
	Scan(dest ...any) error
}

// scanJob reads a row in jobColumns order. uuids go through pgtype.UUID, which is then converted.
func scanJob(row rowScanner) (Job, error) {
	var j Job
	var id, owner pgtype.UUID
	if err := row.Scan(&id, &owner, &j.Title, &j.Description, &j.Company, &j.Location, &j.Status, &j.CreatedAt, &j.ClosedAt); err != nil {
		return Job{}, err
	}
	j.ID = uuid.UUID(id.Bytes)
	j.OwnerID = uuid.UUID(owner.Bytes)
	return j, nil
}

// Create inserts an open job owned by ownerID.
func (s *PgStore) Create(ctx context.Context, ownerID uuid.UUID, in CreateInput) (Job, error) {
	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return Job{}, err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	id := uuid.New()
	row := tx.QueryRow(ctx,
		`INSERT INTO jobs (id, owner_id, title, description, company, location)
		 VALUES ($1, $2, $3, $4, $5, $6) RETURNING `+jobColumns,
		id, ownerID, in.Title, in.Description, in.Company, in.Location)
	j, err := scanJob(row)
	if err != nil {
		return Job{}, err
	}
	if err := outbox.Insert(ctx, tx, j.ID, "job.created", j, time.Now()); err != nil {
		return Job{}, err
	}
	if err := tx.Commit(ctx); err != nil {
		return Job{}, err
	}
	return j, nil
}

// Get returns the job whatever its status.
func (s *PgStore) Get(ctx context.Context, id uuid.UUID) (Job, error) {
	j, err := scanJob(s.pool.QueryRow(ctx, `SELECT `+jobColumns+` FROM jobs WHERE id = $1`, id))
	if errors.Is(err, pgx.ErrNoRows) {
		return Job{}, ErrNotFound
	}
	return j, err
}

// ListOpen returns up to limit open jobs, newest first, after cursor. The returned cursor is non-nil when more
// rows follow; it points at the last row returned.
func (s *PgStore) ListOpen(ctx context.Context, limit int, cursor *Cursor) ([]Job, *Cursor, error) {
	var at, id any // NULL when there is no cursor
	if cursor != nil {
		at, id = cursor.CreatedAt, cursor.ID
	}
	rows, err := s.pool.Query(ctx,
		`SELECT `+jobColumns+` FROM jobs
		 WHERE status = 'open' AND ($1::timestamptz IS NULL OR (created_at, id) < ($1::timestamptz, $2::uuid))
		 ORDER BY created_at DESC, id DESC
		 LIMIT $3`,
		at, id, limit+1)
	if err != nil {
		return nil, nil, err
	}
	defer rows.Close()
	out := make([]Job, 0, limit+1)
	for rows.Next() {
		j, err := scanJob(rows)
		if err != nil {
			return nil, nil, err
		}
		out = append(out, j)
	}
	if err := rows.Err(); err != nil {
		return nil, nil, err
	}
	if len(out) <= limit {
		return out, nil, nil
	}
	out = out[:limit]
	last := out[limit-1]
	return out, &Cursor{CreatedAt: last.CreatedAt, ID: last.ID}, nil
}

// Close marks the job closed. The row is locked, so concurrent closes run one after the other: only the first one
// that finds it open changes it (closed_at is set once). Closing a closed job changes nothing.
func (s *PgStore) Close(ctx context.Context, id, ownerID uuid.UUID) (Job, error) {
	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return Job{}, err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	j, err := scanJob(tx.QueryRow(ctx, `SELECT `+jobColumns+` FROM jobs WHERE id = $1 FOR UPDATE`, id))
	if errors.Is(err, pgx.ErrNoRows) {
		return Job{}, ErrNotFound
	}
	if err != nil {
		return Job{}, err
	}
	if j.OwnerID != ownerID {
		return Job{}, ErrForbidden
	}
	if j.Status == statusOpen {
		j, err = scanJob(tx.QueryRow(ctx,
			`UPDATE jobs SET status = 'closed', closed_at = now() WHERE id = $1 RETURNING `+jobColumns, id))
		if err != nil {
			return Job{}, err
		}
		if err := outbox.Insert(ctx, tx, j.ID, "job.closed", j, time.Now()); err != nil {
			return Job{}, err
		}
	}
	if err := tx.Commit(ctx); err != nil {
		return Job{}, err
	}
	return j, nil
}
