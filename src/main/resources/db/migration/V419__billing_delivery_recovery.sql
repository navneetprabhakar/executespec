-- Only new, verified admissions opt into replay. Historical rows retain NULL.
ALTER TABLE billing_webhook_event ADD COLUMN retry_after timestamptz,
    ADD COLUMN retry_count integer NOT NULL DEFAULT 0;
CREATE INDEX billing_delivery_due ON billing_webhook_event(gateway,retry_after)
 WHERE NOT processed AND retry_after IS NOT NULL AND retry_count<8;

CREATE FUNCTION retain_processed_audit() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF OLD.processing_status='PROCESSED' THEN
   NEW.processing_status := OLD.processing_status;
   NEW.processed_at := OLD.processed_at;
 END IF;
 NEW.attempts := greatest(NEW.attempts,OLD.attempts);
 RETURN NEW;
END $$;
CREATE TRIGGER retain_processed_audit BEFORE UPDATE ON webhook_event_log
 FOR EACH ROW EXECUTE FUNCTION retain_processed_audit();
