# Side-effect outbox

SideEffectOutbox serializes the handler payload before saving it. Keep payload, lastAttemptEvidence
and terminalEvidence as JSON strings in Java with Hibernate JSON binding to the PostgreSQL JSONB
columns from V69 and V291. SideEffectClaimStore uses explicit JSONB casts for JDBC updates.
ChaosScenariosTest checks enqueue and a JSON field read against the migrated pgvector database.
