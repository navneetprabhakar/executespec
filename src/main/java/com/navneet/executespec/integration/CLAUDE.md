# BUILD orchestration boundaries

`RunOrchestrator` coordinates the normal BUILD pipeline; `RunLifecycleService` owns control and
recovery entrypoints. Provider calls remain in agents through `LlmRouter`.

`BuildExecutionPolicyStore` freezes plan-bound execution settings in V403. Crash recovery consumes
that exact snapshot and starts a fresh task transcript after generation recovery. Review and
validation use `AcceptedGenerationVerificationRunner` so commands operate in a disposable copy of
the accepted generation rather than mutating the canonical workspace. The original goal, design
block, confirmation requirements, and benchmark requirement survive recovery.

`RunCompletionPublisher` owns terminal SSE closure, metrics, application events, and activation
tracking. The normal BUILD path persists terminal evidence before SCM admission but calls this
publisher only after automatic publication settles or is refused. Early failures still publish
completion immediately through the public `terminate` entrypoint.

`ContinuationActionRecorder` reserves action budgets as RESERVED. The BUILD admission service marks
EXECUTED only at the prepared physical worker boundary and records its generation-attempt id.
Reserved ceilings survive recovery even if dispatch never happened.

`RunPublicationFence` fails closed on unreadable or superseded Execution-View parent identity and
stopped parent executions. `scm/PublicationAdmissionService` shares that check with manual push and
permanent deployment. Durable publication/provision dispatch repeats it under parent-first locks
before external effects. Prepared artifact identity and workspace authority remain mandatory.

Migration contracts: V401 belongs to `workspacegeneration/CLAUDE.md`; V402 to
`report/CLAUDE.md`; V403 to `state/CLAUDE.md`. Applied migrations are never edited.

Publication admissions retain a live parent-authority check. SCM push/PR/repository creation and
permanent image push/deploy recheck it immediately before dispatch, including legacy publication.
A superseded or stopped parent cannot retain authority obtained earlier in the operation.

BUILD operation claims derive `context.child(taskId)` before binding the physical operation lease.
Both initial and replacement claims preserve the durable run reference while replacing the run-level
placeholder task identity, so initial verification and worker dispatch match the generation capability.

Approval and resume share `PlanGateDecisionEvidence.decimal` for PostgreSQL float8/numeric
rounding parity. A valid immutable approval must remain resumable at six-decimal boundaries.
Executor unwind preserves deterministic workspace diagnostic codes instead of replacing them
with INTERNAL_ERROR; unqualified runtime plans have a safe BUILD_PLAN_RUNTIME_UNSUPPORTED code.

## Terminal evidence precedence (2026-12-10)

`TerminalStatusResolver` checks all-task failure before advisory reviewer/build outcomes,
retaining `FAILED / ALL_TASKS_FAILED` even with a clean review and passing build. Explicit
execution abort still takes precedence; final-task warning remains PARTIAL. Successful work
with clean review remains COMPLETE. Publication gates and durable finalization are unchanged.

## Recovery transaction and queued authority (2026-12-11)

Continuation approval recovery locks the run first and settles one stale queued receipt, its
validation-evidence invalidation and conditional run termination in one transaction. A write
failure rolls the receipt back for retry. A fresh run heartbeat prevents recovery; an already
terminal/cancelled run is not overwritten. The explicit PostgreSQL atomicity fixture uses isolated
entity-generated tables and production repositories, not the complete migration chain.

Every plan-gate handoff receives a fresh queued owner token. A queued Future must still own the
local registration before it attempts the durable queued-to-runtime transfer; the store separately
checks the exact queued owner under its existing run/gate/outbox locks.

## Lifecycle and advisory-review fencing (2026-12-11)

Inherited `PipelineRunLifecycleQueries` and `PipelineRunMetadataQueries` perform narrow updates;
status, pause and paused-resume claims cannot merge stale usage/evidence or overwrite terminal state.
The metadata writer binds plan writes to observed state/version and review JSON to the admitted
review invocation. It publishes status SSE only when the database transition wins.

[V405](../../../../../resources/db/migration/V405__bind_advisory_review_attempt.sql) adds nullable
internal `pipeline_run.review_attempt_id`. Advisory re-review admits one UUID, registers its Future
for cancellation and requires that UUID for terminal settlement. Old validation evidence remains
until the existing report upsert publishes replacement evidence. Missing/failed validation yields
PARTIAL; rejected submission settles only its own admitted review and closes its operation.
Historical reviews are not backfilled or relabelled. Other task/launch authority findings retain
independent repair and qualification requirements.

Before retry submission, no run status or task execution state has changed. Rejected submission
therefore does not restore detached run/task snapshots. It conditionally unwinds only its exact
approval-history document under approval ID/digest/status; concurrent history or receipt ownership
wins over that cleanup.

## Recovery and ownership

[V417](../../../../../resources/db/migration/V417__integration_event_run.sql)
binds the event receipt and integration link inside the reserved run insert. Failed
admission needs provider redelivery. A crash after commit relies on run recovery.
[V418](../../../../../resources/db/migration/V418__slack_installation_identity.sql)
requires one workspace per org. Resolve duplicates before upgrading. Start fresh install
flows after rollout. The five-minute install intent is single-use and records the installer.
Changing teams clears mappings. Delayed invalidation matches both row ID and generation.

Apply dispatches the prepared repository commit by exact worktree and branch using a
fast-forward push. Keep transactional Apply disabled until preparation and end-to-end
publication have been qualified for each eligible workflow.


Webhook runs start with the inbound-pending owner in the same transaction as their V417 link.
InboundRunDispatch transfers ownership once when a worker starts, after verifying the current
runner and tenant, configured adapter, original mode and approval policy. Signed redelivery can
wake the pending run. The periodic sweep uses agent.recovery.auto-resume-on-startup and the existing
recovery delay. Keep old workers drained during rollout. Generic checkpoint recovery ignores the
pre-dispatch marker. Manual submissions and CI PATCH reservations do not set that marker.
