-- Older claims remain unbound. Do not infer payment ownership from the current plan.
ALTER TABLE billing_activation_claim ADD COLUMN subscription_id UUID;
