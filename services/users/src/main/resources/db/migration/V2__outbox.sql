-- Transactional outbox. The profile row and its outbox row are written in one transaction.
-- payload holds the whole envelope; id is both the outbox id and the envelope id.
-- Order is by seq (bigserial), never by created_at (now() is the transaction start, not commit order).
CREATE TABLE outbox (
    seq          bigserial PRIMARY KEY,
    id           uuid UNIQUE NOT NULL,
    aggregate_id uuid,
    type         text,
    payload      jsonb,
    traceparent  text NULL,
    created_at   timestamptz DEFAULT now(),
    published_at timestamptz NULL,
    attempts     int NOT NULL DEFAULT 0,
    last_error   text NULL
);

CREATE INDEX outbox_unpublished_idx ON outbox (seq) WHERE published_at IS NULL;
