ALTER TABLE pending_erasure_obligation ADD COLUMN attempt_id uuid NOT NULL DEFAULT gen_random_uuid();

-- Serialize run admission and erasure intent only for the same actor.
CREATE FUNCTION check_run_erasure_admission() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.created_by_user_id IS NULL THEN RETURN NEW; END IF;
    IF TG_OP = 'UPDATE' AND NEW.created_by_user_id IS NOT DISTINCT FROM OLD.created_by_user_id
       AND NOT (OLD.deleted_at IS NOT NULL AND NEW.deleted_at IS NULL)
       AND NOT (OLD.status IN ('COMPLETE','FAILED','PARTIAL','CANCELLED','ABORTED','REJECTED')
                AND NEW.status NOT IN ('COMPLETE','FAILED','PARTIAL','CANCELLED','ABORTED','REJECTED'))
       THEN RETURN NEW;
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('run-erasure:' || NEW.created_by_user_id, 0));
    IF EXISTS(SELECT 1 FROM pending_erasure_obligation WHERE user_id=NEW.created_by_user_id) THEN
      RAISE EXCEPTION 'Run erasure in progress' USING ERRCODE='55000';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER run_erasure_admission BEFORE INSERT OR UPDATE OF created_by_user_id,deleted_at,status
    ON pipeline_run FOR EACH ROW EXECUTE FUNCTION check_run_erasure_admission();
