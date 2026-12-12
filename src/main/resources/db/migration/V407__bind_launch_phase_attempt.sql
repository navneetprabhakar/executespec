-- Internal ownership of asynchronous launch analysis/planning; do not invent historical authority.
ALTER TABLE execution_run ADD COLUMN phase_attempt_id UUID;
