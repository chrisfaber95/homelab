-- homelab: the logs of the LLM router and the LLM helper (HL-18), in the database `llm`.
-- scripts/lib/postgres.sh (pg_migrate) runs each file here once, in the order of its number, as `postgres`. Never change
-- a file that ran on the box: add the next number.
-- The tables belong to `postgres`. A service's role may add and read rows and nothing else, so a log row stays as it
-- was written.

CREATE TABLE requests (
    seq               bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    id                text UNIQUE,  -- empty for the rows from before request ids
    ts                timestamptz NOT NULL DEFAULT now(),
    caller            text NOT NULL,
    tier              text NOT NULL,
    backend           text NOT NULL,
    escalated_from    text,
    outcome           text NOT NULL CHECK (outcome IN ('ok', 'failed', 'escalated')),
    duration_ms       integer NOT NULL,
    error             text,
    prompt_tokens     integer,
    completion_tokens integer
);
CREATE INDEX requests_ts ON requests (ts);

-- A thumbs-down copies caller, tier and backend from the request, so it stays readable on its own.
CREATE TABLE feedback (
    seq        bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    ts         timestamptz NOT NULL DEFAULT now(),
    request_id text NOT NULL UNIQUE REFERENCES requests (id),
    caller     text NOT NULL,
    tier       text NOT NULL,
    backend    text NOT NULL,
    note       text
);

CREATE TABLE calls (
    seq               bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    ts                timestamptz NOT NULL DEFAULT now(),
    caller            text NOT NULL,
    device            text NOT NULL,
    job               text NOT NULL,
    model             text NOT NULL,
    duration_ms       integer NOT NULL,
    ok                boolean NOT NULL,
    error             text,
    prompt_tokens     integer,
    completion_tokens integer,
    gpu_pct           integer
);
CREATE INDEX calls_ts ON calls (ts);

-- How far llm/import_sqlite.py got in the old SQLite files; only that program (as `postgres`) uses it.
CREATE TABLE sqlite_imports (
    table_name  text PRIMARY KEY,
    last_rowid  bigint NOT NULL,
    row_count   bigint NOT NULL,
    imported_at timestamptz NOT NULL DEFAULT now()
);

GRANT SELECT, INSERT ON requests, feedback TO llm_router;
GRANT SELECT, INSERT ON calls TO llm_helper;
