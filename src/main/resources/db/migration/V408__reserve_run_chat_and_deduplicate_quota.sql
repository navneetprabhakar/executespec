ALTER TABLE pipeline_run ADD COLUMN chat_turn_id uuid, ADD COLUMN chat_turn_until timestamptz;
ALTER TABLE notification ADD COLUMN quota_month varchar(7);
CREATE UNIQUE INDEX uq_notification_quota_month ON notification(user_id, link, quota_month)
    WHERE quota_month IS NOT NULL;
