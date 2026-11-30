CREATE TABLE IF NOT EXISTS sampling_sessions (
    id UUID PRIMARY KEY,
    name VARCHAR(60) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    revision BIGINT NOT NULL DEFAULT 0
);

MERGE INTO sampling_sessions (id, name, created_at)
    KEY (id) VALUES ('00000000-0000-0000-0000-000000000001',
                     'Training Tank', TIMESTAMP WITH TIME ZONE '2026-01-01 00:00:00+00');

CREATE TABLE IF NOT EXISTS samples (
    id UUID PRIMARY KEY,
    session_id UUID NOT NULL REFERENCES sampling_sessions(id),
    cell CHAR(2) NOT NULL CHECK (cell IN ('A1','A2','A3','B1','B2','B3','C1','C2','C3')),
    captured_at TIMESTAMP WITH TIME ZONE NOT NULL,
    ph DOUBLE PRECISION CHECK (ph BETWEEN 0 AND 14),
    turbidity DOUBLE PRECISION,
    temperature DOUBLE PRECISION,
    source VARCHAR(20) NOT NULL
);

CREATE INDEX IF NOT EXISTS samples_session_time ON samples(session_id, captured_at DESC);
