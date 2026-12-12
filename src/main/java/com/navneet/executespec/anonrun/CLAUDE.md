# Anonymous session storage

`AnonymousRunSessionStore` keeps the existing hashed session/claim key layout and public record.
`redis/anonymous-session-mutate.lua` atomically preserves ownership while writing status and gives
both keys the same expiry. `BIND` preserves current status; `IMPORT` cannot replace a newer hashed
record. Dispatcher settlement uses `updateExisting` so delayed work cannot recreate an expired
bearer. Legacy raw-token sessions remain readable under their existing expiry compatibility policy;
new script inputs/values do not include the bearer.

The ownership/concurrency/expiry fixtures now run against real Redis in the integration cohort
(`AnonymousRunSessionStoreTest`). Optional `repair.redis.host` and `repair.redis.port` select an
explicit disposable local instance; otherwise tests use a disposable Redis 7 container. No global
key flush is used. Redis Cluster/mixed-version writers are not qualified by the standalone fixture.
The stub dispatcher and real-dispatch feature defaults are unchanged.
