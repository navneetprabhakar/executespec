# Execution View launch and solution execution

`execution/model/GoalDonenessDecision` gained the additive boolean component
`independentProofGapOnly` (2026-08-05, default false through compatibility constructors — the old
19/20-argument shapes still compile). Only `report/ValidationReportGoalProofEvaluator` sets it
true, on the UNCERTAIN/STOP_BLOCKED branch whose sole remaining gap is the
independent-functional-scope gap; serialization is additive, and legacy persisted JSON without the
field deserializes to false.

`execution/` owns the retained Execution View launch/solution graph. BUILD child creation delegates
to the same customer admission and orchestrator path as other cloud runs; it must not persist a
detached `PipelineRun` or recreate project/repository/provider policy locally.

`ExecutionRun.branch` is checkout/source intent, not publication authority. V373 persists it as
`PipelineRun.checkoutBranch`. Ordinary launches clone that branch and open a fresh generated PR;
only complete continue-on-PR metadata (tracked open repository + PR number + canonical head branch
and exact 40-hex head SHA) also sets `branchOverride` and the immutable publication identity. Both
unified and approved-solution paths
must preserve this distinction, and canonical replay rejects a child with different branch intent.

## Committed reservation and recovery contract (`13ead3f40`)

- `ExecutionSolutionDispatchRegistry` uses the existing V90 unique
  `(solution_id, attempt_number)` row as the durable pre-dispatch claim. Attempt numbers are
  `retryCount + 1`; the row reserves the canonical child UUID before `RunOrchestrator` starts.
- `ReservedPipelineRunStore` inserts and flushes the reserved `PipelineRun` in its own short
  transaction. Replay must match source, creator, host tenant, billing org, and project; an existing
  unrelated row is never adopted.
- A same-process dispatch exception fences/cancels the reserved child before propagating. Provider
  and SCM side effects remain outside the database transaction.
- `ExecutionSolutionObserverRecovery` scans RUNNING approved solutions after startup and on a
  schedule, claims the existing V315 launch recovery lease, and reattaches to the already-persisted
  child. Normal and recovered observers compete for one terminal projection claim, so only the
  winner publishes terminal launch/solution effects.
- These changes add no migration: they reuse V90 uniqueness and V315 recovery fields. The named
  PostgreSQL dispatch-reservation race/replay gate and clean 5,738-test backend verification pass
  at backend checkpoint `13ead3f40`.

Do not describe this as exactly-once provider/tool execution. It fences approved-solution identity
and terminal observation; ordinary WORKING side effects retain their existing recovery semantics.

## Final PR publication admission

`ExecutionBranchService.createFinalPr` is a publication boundary. It must receive every current
backing `PipelineRun` identity for the launch, load each durable row, and pass each row through
`PublicationAdmissionService` before calling GitHub. Each successful admission keeps its workspace
authority lease open across final-branch creation and PR publication, rechecks ownership before
the irreversible SCM call, and closes all leases on success or failure. A missing backing
identity/row or one failed admission returns a structured `FinalPrResult` and performs no Git
operation. The orchestrator
persists that diagnostic as a terminal launch failure and emits no `EXEC_FINAL_PR_CREATED` event.

## Live execution stream access (2026-12-10)

Execution SSE subscriptions use `SseSubscriptionAccess` with the exact `exec:` namespace. Both
scoped and bearer subscriptions reload identity and enforce current feature/tier, undeleted
execution and project-read authority at admission and before each delivery/heartbeat. Cursor
headers, token format and feature defaults are unchanged. Expired/revoked streams close and
require a valid reconnect; no disabled execution capability is enabled by this repair.

## Guarded launch settlement and event commit ordering

`ExecutionRunCasUpdater.casUpdateIf` re-evaluates transition admission after each optimistic conflict and returns false without saving when the current row refuses it. Unified terminal mirroring requires the exact currently linked child and a live planning/executing launch. Existing terminal decisions and stale child results produce no replacement terminal event. Legacy final settlement requires EXECUTING; execution admission rechecks durable plan approval inside the retried mutation. Human-decision resume requires PAUSED.

Launch/solution events are deferred until the enclosing transaction commits; rollback discards them. This preserves current event names and payloads. It is not an event outbox or a guarantee of delivery after process failure. Analysis/planning admission and atomic plan-plus-solution publication now use the phase lifecycle below; remaining legacy graph validation, observer recovery and durable event delivery are separate qualifications.

## Launch phase ownership and atomic graph publication (V407)

[Migration V407](../../../../../resources/db/migration/V407__bind_launch_phase_attempt.sql) adds JSON-hidden `phase_attempt_id`. `ExecutionLaunchPhaseStore` owns short locked admission/update/completion transactions. SETUP/ARCH_REVIEW may enter analysis or planning; duplicate, terminal, approved and already-child-bound admission is refused. Every delayed result carries its exact phase UUID. Completion consumes that identity, preventing replay and same-status replacement races. Architecture approval reloads and locks the current ARCH_REVIEW row. Provider work suspends caller transactions.

`ExecutionPlanPublisher` is mandatory-transaction-only: it writes plan metadata, solutions, mappings and dependency edges inside the owned phase completion. A failed insert rolls back the whole graph and leaves the claim unconsumed. Resolution uses only current linked/selected repositories; explicit foreign UUIDs cannot be recovered by a matching name. Exact names remain supported; ambiguous names fail. This does not close all B226 graph schema/versioned replacement concerns or enable the legacy approval route.

Unified child linkage and plan projection require the phase claim. A child whose linkage loses is cancelled; stale planning results cannot emit plan-ready or failed events. Legacy error settlement and pause notifications also require winning transitions. Canonical plan approval and final publication gates are unchanged. No event outbox or exactly-once provider dispatch is claimed. Drain old phase workers during rollout: historical in-flight rows get no fabricated phase UUID and remain subject to existing reconciliation.

Qualification: 159 focused unit/architecture tests plus nine real PostgreSQL full-context checks and a fresh 393-migration validation/no-op replay. PostgreSQL fixtures prove single concurrent admission, abort/replacement fencing, one-shot publication and complete graph rollback.
