UPDATE indexing_jobs
SET queued_at = COALESCE(next_attempt_at, created_at)
WHERE status = 'PENDING' AND queued_at IS NULL;
