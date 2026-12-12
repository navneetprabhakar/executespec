-- Only new refund commands include the invoice and usage facts required for automatic recovery.
-- Older settlements must be reconciled against existing notes before any action.
ALTER TABLE billing_gateway_obligation
 ADD COLUMN refund_invoice_id uuid,
 ADD COLUMN refund_plan_name text,
 ADD COLUMN refund_plan_tier text,
 ADD COLUMN refund_unused_runs bigint,
 ADD COLUMN refund_total_runs bigint,
 ADD COLUMN refund_document_state text,
 ADD COLUMN refund_credit_id uuid UNIQUE,
 ADD COLUMN refund_document_attempts integer NOT NULL DEFAULT 0,
 ADD COLUMN refund_document_due timestamptz NOT NULL DEFAULT now(),
 ADD CONSTRAINT refund_document_state_ck CHECK (refund_document_state IS NULL OR (
   kind='PRORATED_REFUND' AND refund_invoice_id IS NOT NULL
   AND refund_unused_runs IS NOT NULL AND refund_total_runs IS NOT NULL
   AND refund_unused_runs BETWEEN 1 AND refund_total_runs
   AND ((refund_document_state IN ('PENDING','REVIEW') AND refund_credit_id IS NULL)
        OR (refund_document_state IN ('NOTICE_PENDING','NOTICE_REVIEW','NOTICE_REQUESTED')
          AND refund_credit_id IS NOT NULL AND status='SUCCEEDED'))));
CREATE INDEX refund_document_due_idx ON billing_gateway_obligation(refund_document_due)
 WHERE status='SUCCEEDED' AND refund_document_state IN ('PENDING','NOTICE_PENDING');
