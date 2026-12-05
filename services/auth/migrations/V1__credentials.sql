CREATE TABLE credentials (
    user_id uuid PRIMARY KEY,
    email text NOT NULL,
    password_hash text NOT NULL,
    role text NOT NULL CHECK (role IN ('candidate', 'recruiter')),
    created_at timestamptz DEFAULT now()
);

CREATE UNIQUE INDEX credentials_email_lower_key ON credentials (lower(email));
