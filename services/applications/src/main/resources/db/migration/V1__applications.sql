-- Applications, the local replica of open jobs (filled by the jobs.events consumer in Task 3) and the consumer's
-- idempotency table. Plain SQL; every state change happens in a transaction that locks the application row.
CREATE TABLE applications (
    id           uuid PRIMARY KEY,
    job_id       uuid NOT NULL,
    candidate_id uuid NOT NULL,
    recruiter_id uuid NOT NULL,
    status       text NOT NULL CONSTRAINT applications_status_check
                     CHECK (status IN ('submitted', 'accepted', 'rejected', 'withdrawn')),
    created_at   timestamptz NOT NULL DEFAULT now(),
    updated_at   timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT applications_job_candidate_key UNIQUE (job_id, candidate_id)
);

CREATE TABLE known_jobs (
    job_id     uuid PRIMARY KEY,
    owner_id   uuid NOT NULL,
    status     text NOT NULL CONSTRAINT known_jobs_status_check CHECK (status IN ('open', 'closed')),
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE processed_events (
    event_id     uuid NOT NULL,
    consumer     text NOT NULL,
    processed_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (event_id, consumer)
);
