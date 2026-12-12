-- Unclassified jobs from older workers must never inherit the larger cap.
ALTER TABLE project_architecture_job ADD COLUMN budget_policy varchar(32)
    NOT NULL DEFAULT 'CONFIRMED_V1' CHECK (budget_policy IN ('CONFIRMED_V1', 'STANDARD_V1'));
