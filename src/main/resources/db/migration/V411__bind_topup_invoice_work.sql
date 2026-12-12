-- Leave historical purchases untouched. The original USD quote cannot be inferred from INR.
ALTER TABLE run_topup ADD COLUMN quoted_usd_cents bigint CHECK (quoted_usd_cents > 0);

CREATE TABLE topup_invoice_work (
    topup_id uuid PRIMARY KEY REFERENCES run_topup(id),
    gateway varchar(20) NOT NULL,
    payment_id varchar(100) NOT NULL CHECK (length(trim(payment_id)) > 0),
    amount_minor bigint NOT NULL CHECK (amount_minor > 0),
    currency varchar(3) NOT NULL,
    state varchar(20) NOT NULL CHECK (state IN ('PENDING','REVIEW','ISSUED')),
    retry_at timestamptz NOT NULL DEFAULT now(),
    attempts integer NOT NULL DEFAULT 0,
    invoice_id uuid REFERENCES invoice(id),
    UNIQUE (gateway, payment_id)
);
CREATE INDEX topup_invoice_due ON topup_invoice_work(retry_at) WHERE state='PENDING';
