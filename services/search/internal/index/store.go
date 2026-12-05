package index

import (
	"context"
	"fmt"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgtype"
	"github.com/jackc/pgx/v5/pgxpool"
)

// Store reads and writes search_jobs.
type Store struct {
	pool *pgxpool.Pool
}

// NewStore wraps the pool.
func NewStore(pool *pgxpool.Pool) *Store {
	return &Store{pool: pool}
}

// upsertSQL applies a snapshot: a created event never reopens a closed job, and a closed
// event wins over any earlier state. Replays and duplicates converge on the same row.
const upsertSQL = `INSERT INTO search_jobs (id, title, description, company, location, status, created_at, closed_at)
VALUES ($1, $2, $3, $4, $5, $6, $7, $8)
ON CONFLICT (id) DO UPDATE SET
    title = EXCLUDED.title,
    description = EXCLUDED.description,
    company = EXCLUDED.company,
    location = EXCLUDED.location,
    status = EXCLUDED.status,
    closed_at = EXCLUDED.closed_at
WHERE search_jobs.status <> 'closed' OR EXCLUDED.status = 'closed'`

// Upsert applies one job snapshot inside the caller's transaction. The error chain is kept (%w) so the consumer
// can classify it.
func (s *Store) Upsert(ctx context.Context, tx pgx.Tx, j Job) error {
	if _, err := tx.Exec(ctx, upsertSQL, j.ID, j.Title, j.Description, j.Company, j.Location, j.Status, j.CreatedAt, j.ClosedAt); err != nil {
		return fmt.Errorf("upsert search_jobs: %w", err)
	}
	return nil
}

// Params are the validated inputs of a search. Location is an exact, case-insensitive match when set.
type Params struct {
	Q        string
	Location string
	Limit    int
	Offset   int
}

// Hit is one open job that matches a search.
type Hit struct {
	ID        uuid.UUID
	Title     string
	Company   string
	Location  string
	CreatedAt time.Time
	Score     float64
}

// searchQuery builds the parameterized statement. Values only ever travel as arguments; the text varies only in
// the placeholder numbers of the optional location clause.
func searchQuery(p Params) (string, []any) {
	args := []any{p.Q}
	where := "tsv @@ websearch_to_tsquery('english', $1) AND status = 'open'"
	if p.Location != "" {
		args = append(args, p.Location)
		where += fmt.Sprintf(" AND lower(location) = lower($%d)", len(args))
	}
	args = append(args, p.Limit, p.Offset)
	sql := fmt.Sprintf(`SELECT id, title, company, location, created_at,
    ts_rank_cd(tsv, websearch_to_tsquery('english', $1))::float8 AS score
FROM search_jobs
WHERE %s
ORDER BY score DESC, created_at DESC, id DESC
LIMIT $%d OFFSET $%d`, where, len(args)-1, len(args))
	return sql, args
}

// Search returns one page of open jobs ranked by ts_rank_cd.
func (s *Store) Search(ctx context.Context, p Params) ([]Hit, error) {
	sql, args := searchQuery(p)
	rows, err := s.pool.Query(ctx, sql, args...)
	if err != nil {
		return nil, fmt.Errorf("search: %w", err)
	}
	defer rows.Close()
	hits := []Hit{}
	for rows.Next() {
		var (
			id pgtype.UUID
			h  Hit
		)
		if err := rows.Scan(&id, &h.Title, &h.Company, &h.Location, &h.CreatedAt, &h.Score); err != nil {
			return nil, fmt.Errorf("search: %w", err)
		}
		h.ID = uuid.UUID(id.Bytes)
		hits = append(hits, h)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("search: %w", err)
	}
	return hits, nil
}
