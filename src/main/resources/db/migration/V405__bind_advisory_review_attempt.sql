-- Advisory re-review settlement must identify the exact admitted invocation.
-- Existing runs keep NULL; no historical review is relabelled as a new attempt.
ALTER TABLE pipeline_run ADD COLUMN review_attempt_id UUID;
