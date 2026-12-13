CREATE TABLE fingerprint_index_metadata (
    track_id UUID PRIMARY KEY REFERENCES tracks(id) ON DELETE CASCADE,
    profile_id VARCHAR(64) NOT NULL,
    fingerprint_count BIGINT NOT NULL,
    indexed_at TIMESTAMP WITH TIME ZONE NOT NULL
);
