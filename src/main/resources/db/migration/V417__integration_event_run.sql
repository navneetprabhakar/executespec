-- NULL covers historical deliveries and deliberately ignored events.
ALTER TABLE integration_event_log ADD COLUMN run_id varchar(255);
CREATE UNIQUE INDEX integration_event_run ON integration_event_log(run_id) WHERE run_id IS NOT NULL;
