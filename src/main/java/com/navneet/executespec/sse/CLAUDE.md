# SSE delivery and authorization

`SseSubscriptionAccess` creates a credential-bound access check. HTTP subscribers must pass it
to the three-argument `SseBroadcaster.subscribe` overload. Run, Execution View and operator
benchmark controllers supply their existing resource guards; the transport does not duplicate
run/project/feature policy. Legacy no-check overloads remain internal compatibility/test seams.

Admission checks run before replay reads. The per-subscriber writer checks authority before
every connected comment, replay/live frame and idle heartbeat. Rejection or lookup failure
aborts that lane, discards queued frames and requests bounded emitter closure. Idle checks
follow the existing 15-second heartbeat; global logout follows the flag service's existing
cross-instance propagation (Redis plus 60-second fallback refresh). A frame already authorized
and in socket I/O cannot be recalled. This is not an instantaneous distributed revocation claim.

Identity/resource lookups execute on the isolated, tracing-context-wrapped delivery writer,
never on run producers or the single maintenance sweep. Existing bounded queues, stalled-send
retirement, replay ordering, cursor de-duplication and admission limits remain. Extra database
reads per delivered frame require deployment load qualification; do not weaken access checks
or raise queue limits to hide a slow subscriber/authorization store.

Tests: `SseSubscriptionAccessTest`, `SseEmitterAuthorizationTest`, `SseControllerTest`,
`ExecutionControllerAuthorizationTest`, `BenchmarkSseAuthorityTest`, and existing broadcaster
replay/non-blocking tests. No live Redis/multi-instance/browser qualification is inferred.
