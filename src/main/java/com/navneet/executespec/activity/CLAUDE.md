
## Recovery and ownership

[V415](../../../../../resources/db/migration/V415__plan_activity_delivery.sql) queues
feed and audit independently on first V348 approval or rejection. The listener runs after
commit. PlanActivityDelivery retries every 30 seconds and deletes each row in the same
transaction as its append. A failed append stays pending for at least one minute.
Monitor the oldest pending row. Historical decisions are excluded. Drain older binaries
before rollout to avoid a second delivery from an old listener.
