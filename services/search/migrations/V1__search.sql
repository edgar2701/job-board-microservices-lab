CREATE TABLE search_jobs (
    id          uuid PRIMARY KEY,
    title       text NOT NULL,
    description text NOT NULL,
    company     text NOT NULL,
    location    text NOT NULL,
    status      text NOT NULL CHECK (status IN ('open', 'closed')),
    created_at  timestamptz NOT NULL,
    closed_at   timestamptz NULL,
    tsv         tsvector GENERATED ALWAYS AS (
        setweight(to_tsvector('english', title), 'A') ||
        setweight(to_tsvector('english', company), 'B') ||
        setweight(to_tsvector('english', location), 'C') ||
        setweight(to_tsvector('english', description), 'D')
    ) STORED
);

CREATE INDEX search_jobs_tsv_idx ON search_jobs USING GIN (tsv);

CREATE TABLE processed_events (
    event_id     uuid NOT NULL,
    consumer     text NOT NULL,
    processed_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (event_id, consumer)
);
