CREATE TABLE users (
    id           uuid PRIMARY KEY,
    email        text NOT NULL,
    display_name text NOT NULL CONSTRAINT users_display_name_len CHECK (char_length(display_name) BETWEEN 1 AND 80),
    bio          text CONSTRAINT users_bio_len CHECK (bio IS NULL OR char_length(bio) <= 500),
    created_at   timestamptz NOT NULL DEFAULT now(),
    updated_at   timestamptz NOT NULL DEFAULT now()
);

CREATE UNIQUE INDEX users_email_lower_key ON users (lower(email));
