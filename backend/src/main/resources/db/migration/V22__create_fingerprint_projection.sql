-- Rows survive track deletion so a pending removal can be replayed after a crash.
-- Keep this table during rollback until all pending writes have been reconciled.
CREATE TABLE fingerprint_projection (
    track_id UUID PRIMARY KEY,
    index_id INTEGER GENERATED ALWAYS AS IDENTITY UNIQUE NOT NULL,
    revision BIGINT NOT NULL DEFAULT 0,
    pending BYTEA,
    CHECK (index_id > 0 AND revision >= 0)
);

CREATE TABLE fingerprint_generation (
    singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
    generation UUID NOT NULL,
    rocks_only BOOLEAN NOT NULL DEFAULT FALSE
);
