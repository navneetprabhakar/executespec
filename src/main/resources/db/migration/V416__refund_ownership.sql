ALTER TABLE billing_gateway_obligation ADD COLUMN refund_owner uuid,
 ADD COLUMN refund_expiry timestamptz;
-- Legacy commands lacked a provider key. Require reconciliation before settlement.
UPDATE billing_gateway_obligation SET status='UNSUPPORTED',
 last_error='Legacy refund requires provider reconciliation before manual settlement'
 WHERE kind='PRORATED_REFUND' AND status IN ('PENDING','FAILED');
