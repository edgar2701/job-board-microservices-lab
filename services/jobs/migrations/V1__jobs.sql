CREATE TABLE jobs (
    id          uuid PRIMARY KEY,
    owner_id    uuid NOT NULL,
    title       text NOT NULL CHECK (char_length(title) BETWEEN 1 AND 120),
    description text NOT NULL CHECK (char_length(description) BETWEEN 1 AND 4000),
    company     text NOT NULL CHECK (char_length(company) BETWEEN 1 AND 120),
    location    text NOT NULL CHECK (char_length(location) BETWEEN 1 AND 120),
    status      text NOT NULL DEFAULT 'open' CHECK (status IN ('open', 'closed')),
    created_at  timestamptz NOT NULL DEFAULT now(),
    closed_at   timestamptz NULL
);

CREATE INDEX jobs_open_created_idx ON jobs (created_at DESC, id DESC) WHERE status = 'open';
