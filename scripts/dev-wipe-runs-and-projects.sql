-- Run only on an explicitly marked, quiescent disposable database via the wrapper.
-- Preserve every other public table byte-for-byte as JSONB multisets after the documented
-- counter resets and sandbox unlink. Unreviewed cascades or immutable records abort the reset.
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL lock_timeout = '5s';
SET LOCAL row_security = off;
SET LOCAL search_path = pg_catalog, public;
DO $reset$
DECLARE
    targets text[] := ARRAY[
        'agent_inbox',
        'agent_message',
        'agent_task',
        'background_validation',
        'compaction_event',
        'event_log',
        'file_lock',
        'gate_event',
        'gate_record',
        'integration_event_log',
        'integration_run',
        'merge_conflict',
        'model_task_metric',
        'notification',
        'plan_effectiveness',
        'plan_version',
        'preview_metrics',
        'preview_registry',
        'project_architecture_doc',
        'project_chat_message',
        'project_code_map',
        'project_document_chunk',
        'project_document',
        'project_member',
        'project_memory_snapshot',
        'project_repo_link',
        'project_run_ledger',
        'project_slack_channel',
        'project_spec_template',
        'project_repo',
        'pull_request_record',
        'run_code_map',
        'run_cost_log',
        'run_recovery',
        'run_repo_snapshot',
        'run_repo',
        'side_effect_outbox',
        'slack_notification_log',
        'test_plan',
        'test_result',
        'test_task',
        'triage_outcome',
        'validation_report',
        'execution_context_handover',
        'execution_solution_dependency',
        'execution_solution_repo',
        'execution_solution_run',
        'execution_solution',
        'execution_run',
        'pipeline_run',
        'activity_feed',
        'contract_drift_event',
        'contract_consumer',
        'contract_version',
        'contract_registry',
        'standards_violation',
        'project_standard_override',
        'adr',
        'arch_invariant_violation',
        'arch_invariant',
        'project_config',
        'project'
    ];
    relation text;
    changed boolean;
BEGIN
    IF current_database() !~ '^executespec_disposable_[a-z0-9_]+$'
        OR inet_server_addr() IS DISTINCT FROM inet '127.0.0.1'
        OR shobj_description((SELECT oid FROM pg_database WHERE datname=current_database()),'pg_database')
            IS DISTINCT FROM 'executespec disposable reset allowed' THEN
        RAISE EXCEPTION 'Refusing unmarked or non-local database';
    END IF;

    FOR relation IN SELECT tablename FROM pg_tables WHERE schemaname='public' ORDER BY tablename LOOP
        EXECUTE format('LOCK TABLE public.%I IN ACCESS EXCLUSIVE MODE',relation);
    END LOOP;

    UPDATE public.app_user SET sandbox_project_id=NULL, personal_run_count=0
      WHERE sandbox_project_id IS NOT NULL OR personal_run_count<>0;
    UPDATE public.org SET monthly_run_count=0 WHERE monthly_run_count<>0;

    CREATE TEMP TABLE protected_rows(name text, body jsonb) ON COMMIT DROP;
    FOR relation IN SELECT tablename FROM pg_tables WHERE schemaname='public'
                       AND NOT (tablename=ANY(targets)) LOOP
        EXECUTE format('INSERT INTO pg_temp.protected_rows SELECT %L,to_jsonb(t) FROM public.%I t',
                       relation,relation);
    END LOOP;

    FOREACH relation IN ARRAY targets LOOP
        IF to_regclass(format('public.%I',relation)) IS NOT NULL THEN
            EXECUTE format('DELETE FROM public.%I',relation);
        END IF;
    END LOOP;
    SET CONSTRAINTS ALL IMMEDIATE;
    FOR relation IN SELECT tablename FROM pg_tables WHERE schemaname='public'
                       AND NOT (tablename=ANY(targets)) LOOP
        EXECUTE format('WITH before_reset AS (SELECT body FROM pg_temp.protected_rows WHERE name=%L),
                             after_reset AS (SELECT to_jsonb(t) FROM public.%I t)
                        SELECT EXISTS ((TABLE before_reset EXCEPT ALL TABLE after_reset)
                            UNION ALL (TABLE after_reset EXCEPT ALL TABLE before_reset))',relation,relation)
          INTO changed;
        IF changed THEN RAISE EXCEPTION 'Reset would change retained table %', relation; END IF;
    END LOOP;
END
$reset$;
COMMIT;
