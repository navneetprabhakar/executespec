ALTER TABLE preview_registry
  ADD COLUMN operation_id uuid,
  ADD COLUMN operation_until timestamptz,
  ADD CONSTRAINT preview_operation_pair CHECK ((operation_id IS NULL) = (operation_until IS NULL));
CREATE INDEX preview_registry_recovery ON preview_registry(status, operation_until, expires_at);
