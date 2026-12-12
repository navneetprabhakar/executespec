-- A V348 first decision queues two independent deliveries. No historical replay.
CREATE TABLE plan_activity_delivery (
    run_id text NOT NULL,
    surface text NOT NULL CHECK (surface IN ('ACTIVITY','AUDIT')),
    payload jsonb NOT NULL,
    retry_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run_id, surface)
);
CREATE INDEX plan_activity_due ON plan_activity_delivery(retry_at);

CREATE FUNCTION queue_plan_activity() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO plan_activity_delivery(run_id, surface, payload)
    SELECT NEW.run_id, s.surface, jsonb_build_object(
        'runId', NEW.run_id, 'projectId', r.project_id, 'decision', NEW.decision_kind,
        'actorUserId', NEW.resolved_by_user_id, 'actorEmail', u.email,
        'actorDisplayName', nullif(trim(concat_ws(' ',u.first_name,u.last_name)), ''),
        'runTitle', r.run_title)
    FROM pipeline_run r
    LEFT JOIN app_user u ON u.id = NEW.resolved_by_user_id
    CROSS JOIN (VALUES ('ACTIVITY'), ('AUDIT')) s(surface)
    WHERE r.run_id = NEW.run_id AND r.project_id IS NOT NULL;
    RETURN NEW;
END $$;

CREATE TRIGGER queue_plan_activity_after_resolution
AFTER UPDATE ON gate_record FOR EACH ROW
WHEN (NEW.gate_type='PLAN' AND NEW.admission_contract_version=1
      AND OLD.decision_kind IS NULL AND NEW.decision_kind IN ('APPROVE','REJECT'))
EXECUTE FUNCTION queue_plan_activity();
