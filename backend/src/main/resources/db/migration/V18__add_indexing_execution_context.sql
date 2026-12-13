ALTER TABLE indexing_jobs ADD COLUMN execution_id UUID;
ALTER TABLE indexing_jobs ADD COLUMN execution_created_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE indexing_jobs ADD COLUMN queued_at TIMESTAMP WITH TIME ZONE;
