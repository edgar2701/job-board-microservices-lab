-- Extension in the default DB and in template1, so every service DB inherits it.
CREATE EXTENSION IF NOT EXISTS pg_stat_statements;
\connect template1
CREATE EXTENSION IF NOT EXISTS pg_stat_statements;
\connect postgres

CREATE DATABASE auth;
CREATE DATABASE users;
CREATE DATABASE jobs;
CREATE DATABASE applications;
CREATE DATABASE search;
CREATE DATABASE notifications;
