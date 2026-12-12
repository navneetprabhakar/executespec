-- Restore database authority omitted by V392 without rewriting applied migrations.
-- Existing inconsistent receipts deliberately fail validation; do not rewrite immutable evidence.
ALTER TABLE workspace_publication_repository_provision
    ADD CONSTRAINT ck_workspace_publication_provision_exact_remote CHECK (
        state <> 'PROVISIONED'
        OR remote_identity_digest IS NOT DISTINCT FROM target_repository_identity_digest
    );

-- SQL UNKNOWN must not allow a PREPARED receipt without the actual Git identities.
ALTER TABLE workspace_publication_repository_receipt
    ADD CONSTRAINT ck_workspace_publication_prepared_object_ids CHECK (
        state <> 'PREPARED'
        OR (parent_commit_id IS NOT NULL AND tree_id IS NOT NULL AND commit_id IS NOT NULL
            AND parent_commit_id ~ '^([0-9a-f]{40}|[0-9a-f]{64})$'
            AND tree_id ~ '^([0-9a-f]{40}|[0-9a-f]{64})$'
            AND commit_id ~ '^([0-9a-f]{40}|[0-9a-f]{64})$')
    );

-- Child evidence remains append-only while its owning attempt exists. A legitimate parent
-- retention deletion has already removed that attempt before PostgreSQL invokes its FK cascade.
-- Existing parent/run retention guards still decide whether that parent deletion is authorized.
CREATE OR REPLACE FUNCTION reject_workspace_generation_environment_receipt_mutation()
RETURNS TRIGGER AS $$
BEGIN
    IF TG_OP = 'DELETE' AND NOT EXISTS (
        SELECT 1 FROM workspace_generation_attempt WHERE id = OLD.attempt_id
    ) THEN
        RETURN OLD;
    END IF;
    RAISE EXCEPTION 'workspace generation environment receipts are append-only';
END;
$$ LANGUAGE plpgsql;
