-- Transactional outbox, same DDL as services/jobs. The row is written in the business transaction;
-- a polling relay publishes in seq order (Task 3). id is the envelope id.
CREATE TABLE outbox (
    seq          bigserial PRIMARY KEY,
    id           uuid NOT NULL UNIQUE,
    aggregate_id uuid NOT NULL,
    type         text NOT NULL,
    payload      jsonb NOT NULL,
    traceparent  text NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    published_at timestamptz NULL,
    attempts     int NOT NULL DEFAULT 0,
    last_error   text NULL
);

CREATE INDEX outbox_pending_idx ON outbox (seq) WHERE published_at IS NULL;
