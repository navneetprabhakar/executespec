-- psql -X -v ON_ERROR_STOP=1 -f scripts/preflight-legacy-upgrade.sql
-- Run against the intended Flyway schema BEFORE allowing auto-migration.
-- Read-only. No user, payment or subscription identifiers are emitted.
\set ON_ERROR_STOP on
BEGIN READ ONLY;
DO $$
DECLARE
  head integer;
  conflicting bigint;
BEGIN
  SELECT max(version::integer) INTO head FROM flyway_schema_history
   WHERE success AND version ~ '^[0-9]+$';
  IF head IS NULL OR EXISTS(SELECT FROM flyway_schema_history WHERE NOT success) THEN
    RAISE EXCEPTION 'Review absent or failed migration history before upgrading';
  END IF;
  IF head >= 23 AND head < 165 THEN
    -- V141 deletes TEAM. V144 renames TEAM to MAX. V165 deletes MAX.
    SELECT count(*) INTO conflicting FROM billing_subscription s
      JOIN billing_plan p ON p.id=s.billing_plan_id
     WHERE p.tier='MAX' OR (head<144 AND p.tier='TEAM');
    IF conflicting > 0 THEN
      RAISE EXCEPTION '% subscriptions reference plans affected by V141 or V165. Reconcile all statuses before migration.', conflicting;
    END IF;
    RAISE NOTICE 'Preserve historical tier snapshots and verify plan mappings on a restored copy before upgrading';
  END IF;
  IF head >= 20 AND head < 418 AND EXISTS (
      SELECT FROM org_slack_integration GROUP BY org_id HAVING count(*)>1) THEN
    RAISE EXCEPTION 'Resolve multiple Slack installations per organization before V418';
  END IF;
END $$;
ROLLBACK;
