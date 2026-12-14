-- Fail before DROP if a legacy catalog was connected instead of a fresh volume.
ALTER TABLE audio_fingerprints ADD CONSTRAINT requires_empty_fingerprint_catalog CHECK (FALSE);
DROP TABLE audio_fingerprints;
ALTER TABLE fingerprint_generation DROP COLUMN rocks_only;
