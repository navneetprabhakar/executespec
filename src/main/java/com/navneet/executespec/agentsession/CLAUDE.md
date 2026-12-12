# Package: `agentsession`

## Streamed controlled-error contract (2026-08-02)

`AgentStreamTurnRunner` persists and emits the same typed terminal error for turn-budget exhaustion
and projected-call cap rejection. Payloads carry stable code/category, safe message, retryability,
one action, and cost/cap when known. Web preserves `ACTION_REQUIRED` as controlled 422 evidence.

Backend protocol for the CLI and VS Code agent shells. This package owns durable agent sessions,
turns, action events, the action catalog, deterministic first-pass intent classification, repo to
project resolution, gate decision cards, and the streaming chat bridge that records open-ended
turns separately from runs.

## Boundaries

- Terminal/CLI/VS Code work that touches this package must cite the terminal audit register
  (`docs/plans/terminal-audit-register-2026-06-20.md`) and carry the relevant
  `TERM-AUDIT-SERVER-*` tag in docs/PRs.
- `agent_session` / `agent_turn` are **not** `pipeline_run`. Open-ended conversation can inspect,
  interpret, or propose work without becoming a billable execution run. Session list responses may
  include a read-only latest linked-run summary (`latestLinkedRun*`) derived from the most recent
  `agent_turn.linked_run_id`; this is operator UI recovery metadata, not a second run authority.
- Cost-bearing or destructive actions are returned as typed confirmation-required proposals. This
  package must not approve a plan gate or create/approve a run implicitly from ambiguous chat text.
- Streaming turns first emit and persist an orchestrator route decision. Non-run routes receive a
  read-only tool surface only; implementation/lifecycle/local/destructive decisions stop at a typed
  proposal or rejection until the client performs an explicit confirmed action. When WEB streaming
  calls `SpecChatService` with the read-only allow-list, its system prompt must not advertise legacy
  direct run-control tools; web run creation stays on the structured `create_cloud_run` proposal and
  confirmation path. The allow-list includes both `search_repo_files` and its bounded,
  revision-pinned `read_repo_file_range` companion, plus deterministic
  `list_public_http_surface` for exact Spring routes including the servlet context path; filtering
  these leaves the Web Agent able to find annotations but unable to inspect their surrounding code
  or report the real public endpoint.
- `create_cloud_run` is emitted only for `CODE_RUN_REQUIRED` decisions whose policy allows the Run
  API. Missing project/repository context and read-only permission mode return explanation-only
  `IMPLEMENTATION_PROPOSAL` decisions with no confirmation card. That blocked state is now a typed
  contract (`dto/AgentActionContext`: `requiredContext[]`, `blockingReasons[]`, `confirmable`,
  `recommendedAction`, `projectSelectionRequired`) carried on both `OrchestratorDecision` and the
  `TypedAction` itself, so clients decide confirmability from structured fields rather than prose,
  and a turn replayed from `agent_turn.proposed_action_json` keeps the same contract after reload.
  The context is nullable for rows persisted before it existed; clients must treat absent context
  as unknown, never as confirmable.
  Interrogative questions ABOUT code are never code changes (P1-3, 2026-08-01): a mutation
  keyword counts only when at least one clause uses it outside an interrogative-information
  context, so "which files implement the simulation logic?" routes read-only while polite
  imperatives ("can you implement …") and mixed messages ("Explain X. Then implement Y") remain
  confirmation-gated run proposals. The live dev misroute that produced a paid run card for that
  exact question is pinned in the corpus (`read-0451`).
  Imperative code-generation vocabulary includes `build`; the exact request “i want to build a
  simple web ui todo app” must therefore become a cloud-run proposal with project context, or the
  typed project-selection blocker without it, never an inline model answer that can end at the
  conversation output limit.
  Write authority is part of that context: `InterpretIntentRequest.projectWriteAuthorized` carries
  the caller's resolved project write authority into routing, and an explicit `false` returns
  `AgentActionContext.writeScopeRequired()` with `runApiAllowed=false` so a `PROJECT_VIEWER` never
  sees a confirmable run card whose confirmation would 403. `null` means the caller did not evaluate
  authority; the submission gate's `assertCanWrite` remains the authority in every case. The legacy
  `/api/spec/chat` route-decision preview does not evaluate it.
  `AgentIntentDecisions.decision(...)` enforces the invariant
  structurally and throws when a `create_cloud_run` action is built with a blocked context, a
  disallowed Run API, or a missing/blank `projectId`. Non-run decisions must never reach
  `/api/orchestrator/turn/confirm` or produce “stored orchestrator decision is not a run route”.
- `POST /api/orchestrator/turn` is the non-stream primary decision endpoint. It uses the same
  deterministic route/policy contract, persists `ORCHESTRATOR_DECISION`, and uses client `turnId`
  as the idempotency key.
- The orchestrator trace records which engine actually decided. `AgentIntentService.RouteAttribution`
  carries the deterministic branch or the exact classifier provider/model/promptId plus
  `classifierAttempted`, and `AgentTracePayloadFactory` writes those verbatim. Do not reintroduce a
  hardcoded `modelProvider=deterministic` / `model=none`: this trace is reconciled against
  `run_step_usage` and `llm_usage_attempt_intent`, so a false attribution contradicts the ledger.
- Streaming turns route, guard and persist `AgentStreamTurnSupport.routedUserText(request)` — the
  last user entry of the conversation the provider will execute — not `request.message()`, which
  the runner discards whenever `conversation` is non-empty.
- Provider-free scripted stream evidence is reachable only for the reserved server-minted
  `web-qa-*` session namespace when `web-qa` is the sole active profile and
  `executespec.live-llm.enabled=false`. Missing/mixed profiles, local/dev/test, a null environment,
  live dispatch, and ordinary session ids all fail closed; ordinary sessions continue through the
  real stream path and never inherit fixture events.
- The deterministic run-id grammar accepts only a canonical UUID. A bare hex token is not a run id:
  commit SHAs, hex-looking words and long digit strings used to produce credit-charging
  approve/cancel confirmation cards for the wrong target.
- The action catalog must resolve every action type a router can emit (including `cancel_run`), and
  its tier ladder mirrors `TierEnforcementService.TIER_RANK` — PRO_PLUS and BYOK are paid tiers, and
  an unrecognised tier throws instead of silently degrading to FREE.
- `agent_usage_ledger` is the future meter for open-ended CLI/VS Code conversation usage. Run
  credits and refunds remain owned by the existing run approval path. Streaming chat writes usage
  here with `billingPolicy=INCLUDED` until a separate conversation billing/fair-use policy exists.
- CLI and VS Code should consume the same `/api/agent/**` protocol instead of implementing separate
  agents.
- `DELETE /api/agent/sessions/{sessionId}/history` is the canonical explicit transcript reset for
  Web, CLI, and VS Code. It verifies session ownership, deletes durable events and turns while
  retaining the session shell and immutable usage ledger, and is idempotent when repeated.
- `POST /api/agent/sessions/{sessionId}/archive` (alias `/close`) is the non-destructive
  conversation terminal lifecycle. It locks and tenant-authorizes the session, is idempotent after
  `ARCHIVED`, rejects closure while a `STREAMING` turn, client-owed local-hands result, or active
  single-writer reservation exists, and preserves turns, action evidence, usage, and run links.
  Session lists include archived rows by default (or accept `includeArchived=false`), while
  `/turns/page` returns `totalTurns`, `hasMore`, `nextBeforeTurnId`, and lifecycle metadata.
  Archive and every durable mutation admission serialize on the same pessimistically locked
  session row, preventing a turn, action event/result, confirmation, or recorded message from
  committing against a stale `ACTIVE` read after archive. Subagent parent mutations take that same
  parent lock; archive rejects active READY/RUNNING children, and a child cannot complete while it
  still owns active descendants.
- `PUT /api/agent/sessions/{sessionId}/route` persists the conversation provider/model after
  entitlement validation. These values route chat replies only and are deliberately excluded from
  generated-run confirmation unless a client sends explicit execution-route fields.
- Canonical child-agent control is exposed under `POST /api/agent/sessions/{parentSessionId}/subagents`
  (bounded read-only role-contract execution), `POST /api/agent/sessions/{parentSessionId}/subagents/eligibility`
  (side-effect-free deterministic parent-coordinator decision),
  `POST /api/agent/sessions/{parentSessionId}/subagents/coordinator` (explicit, feature-flagged
  coordinator-triggered automatic execution), and
  `POST /api/agent/sessions/{parentSessionId}/subagents/cancel` (parent cancellation propagation).
  Both the decision and spawn paths require the authenticated session owner; child execution is
  read-only and cannot acquire run authority. Eligibility is advisory and spawn repeats limits
  transactionally, so a stale probe cannot bypass depth, child-count, or aggregate tree budgets.
  The canonical chat turn does not expose `spawn_subagent` / `spawn_subagents` to the model because
  those calls spend provider budget and the turn protocol does not carry a scoped, expiring,
  single-use spend confirmation. Explicit REST/coordinator calls still use the same service/protocol
  seam and return structured child evidence. The batch
  tool accepts one to four independent role-contract requests, reserves every child before
  execution, and returns partial results/failures without granting write, shell, run, or approval
  authority. The REST endpoints are
  compatibility/control-plane surfaces rather than a second execution implementation.
  When the operator enables `agent.subagents.coordinator-auto.enabled`, that model-requested tool
  path upgrades to the coordinator reservation boundary and emits the same atomic
  `SUBAGENT_COORDINATOR_ACCEPTED` audit event; the default-off path remains backward compatible.
  The coordinator endpoint additionally requires `automatic=true`, `trigger=COORDINATOR`, a fresh
  eligible decision, and `agent.subagents.coordinator-auto.enabled=true`; it never grants write or
  run authority. Child reservation and `SUBAGENT_COORDINATOR_ACCEPTED` parent activity are written
  in one transaction with the actual child id, so a stale eligibility probe cannot leave a false
  acceptance event when another coordinator wins the slot.

  Tree turn/cost budget exhaustion is returned as HTTP 422 with the typed
  `SUBAGENT_*_BUDGET_EXHAUSTED` error code; it is a client-correctable outcome, not an opaque 500.
  `POST /api/agent/sessions/{parentSessionId}/subagents/batch` is the bounded fan-out surface: it
  accepts at most four unique requests for the same parent, reserves every child before model
  execution, consumes those exact persisted child handles (no second spawn), then runs the children concurrently on a fixed pool. A sibling failure cancels active
  children through the parent protocol and the response preserves successful results plus explicit
  request/child failure records. When `agent.subagents.coordinator-auto.enabled` is enabled, the
  batch path performs a fresh eligibility preflight for every request and reserves through
  `spawnAndRecordCoordinator`, so every accepted child has the same atomic
  `SUBAGENT_COORDINATOR_ACCEPTED` audit event as single-child delegation. This is real server-side
  concurrency, not a client-side loop or model-prompt claim; all child turns still pass the normal
  budget and read-only route checks. The flag remains default-off.
- Provider choice is cross-surface account state, not a client-local default. Session creation and
  turns must use `AiProviderPreferenceService`: explicit provider input updates
  `app_user.preferred_ai_provider`; omitted input resolves from that preference.
- Migration `V257__seed_coordinator_subagent_flag.sql` seeds the coordinator-triggered execution
  flag OFF; enabling it remains an explicit operator decision and does not grant child write/run
  authority.
- Web/CLI/VS Code streaming turns may also send an explicit `modelOverride`. The server resolves
  its provider from the model registry, enforces `ModelAccessService` and provider/model
  compatibility, persists the session default, and applies the override only to that next turn.
  `AgentStreamTurnStarter` resolves provider and model as one pair: a provider change without a
  model clears the old provider's session model and falls back through the selected provider's
  registry route. It must never combine a new provider with a stale model from an earlier turn.
- Common chat is not only a run launcher. When an `agent_session` has a `projectId`, the streaming
  turn path binds `ProjectChatTools` through `SpecChatService` so CLI and VS Code can answer
  project/code questions with the same architecture, memory, document, tech-debt, and source-search
  tools used by web project chat.
- The read-only chat tool surface also includes `web_search` / `web_fetch` (from
  `specchat/WebSearchChatTools`, SSRF-hardened, content returned `untrusted`-flagged) so the agent
  can ground answers in public web pages. The worker-only `tool/` web tools stay out of chat. Chat
  uploads go through `AgentAttachmentService` (`POST /api/agent/sessions/{id}/attachments`): every
  file is type/size/extract/injection-validated and stored sanitized in `AgentAttachmentStore`
  (Redis), then injected server-side as untrusted-delimited context via
  `StreamTurnRequest.attachmentIds` — never client-controlled delimiting. PNG/JPEG/GIF/WebP
  uploads stay capped at 10 MB and are retained as short-lived raw bytes for provider-native image
  parts; OpenAI-wire, Gemini, and Anthropic forced-tool requests receive the bytes as image data,
  while unsupported binary formats remain rejected. Image bytes never enter textual logs or the
  untrusted text block.
- Run-scoped web agent sessions persist `agent_session.run_id` (V246). Creation must validate the
  run through `RunAccessGuard`; if the caller also sends `projectId`, it must match the run's
  project. Streaming turns pass the scoped run id into `SpecChatService` as context instead of
  relying only on a UI message prefix.
- Action events that belong to a local/terminal action must persist the first-class
  `agent_action_event.action_id` (V247), not only a nested payload field, so CLI/web clients can
  correlate permission prompts and action results after reload.
- Child agents use the bounded `subagent/SubagentProtocolService` seam. A child is a persisted
  `agent_session` with parent/depth/role/turn-budget/cost-budget metadata in append-only
  `agent_action_event` rows. Executors must call `authorizeNextTurn` before every child turn;
  `start` must explicitly claim a READY child before execution, and completion is accepted only
  from RUNNING; verifier completion requires nonblank citation-and-summary evidence. Each admitted child turn refreshes the session
  heartbeat in the admission transaction, so a long-running model call is not mistaken for a stale
  child by startup recovery. Spawn also reserves against the complete descendant
  tree (48 turns / $8 requested-cost ceiling rooted at one parent), so nested fan-out cannot
  multiply an otherwise valid per-child budget. The foundation does not dispatch a model itself.
  The future write-capable path has a separate, fail-closed authority seam: `reserveWriter` uses a
  pessimistic parent-session lock and append-only `SUBAGENT_WRITER_RESERVED` /
  `SUBAGENT_WRITER_RELEASED` events to permit at most one active reservation per explicit workspace
  scope. `authorizeWriter` must be called before every mutation and `releaseWriter` is
  terminal/idempotent. All writer reserve/mutate/execute/release endpoints additionally require
  PAT transport proven by `JwtAuthenticationFilter`; a caller-declared CLI surface is never an
  authentication credential. `ImplementerMutationService` is the deliberately narrow opt-in execution
  seam: the `IMPLEMENTER_V1` contract is disabled by default, requires CLI/VS Code local-hands
  sessions, proven session ownership, a server-derived workspace scope, an active exact-scope
  reservation, and only `writeFile`/`editFile`. `ImplementerExecutionService` adds the bounded
  WORKHORSE model loop behind that seam: read/search/diff plus file mutation and build/test tools
  are allowlisted, the reservation is rechecked before every round and mutation, checkpoints are
  persisted before and after the pass, terminal turns are recorded, and the reservation is released
  on success/failure. It remains disabled by default and WEB sessions are rejected. Read-only child
  behavior remains unchanged.
- **The writer seam executes on the SERVER, not on the caller's machine (RR-495).** The CLI/VS Code
  gate describes who may call it, not where the bytes land: every tool it binds is a server tool. The
  scope is therefore derived from server state by `subagent/ImplementerWorkspaceScope` — the run
  workspace for a run-scoped session, otherwise
  `<agent.workspace>/agent-sessions/<sessionId>` — and the request may only narrow it with a
  *relative* subpath proven contained by `security/SafeWorkspacePath`. A caller-supplied absolute
  path is refused with an explicit message rather than reinterpreted, because a client that sent one
  believed it was addressing its own filesystem. Previously any existing writable server directory
  was accepted, which made an enabled flag a remote write/read/build-execution primitive. A genuine
  client-side writer still needs the signed tool-call/result envelope protocol the run pipeline
  uses; this containment is not that protocol.
- Local-hands reconnect recovery reconstructs pending tool calls across every still-active session
  for a run, using the latest event timestamp per action id. This matters while an old CLI/VS Code
  session is being retired and a replacement session reconnects; callers must not assume the newest
  session contains the complete action stream.
- If crash recovery resumes from a snapshot taken before a remote result was delivered, the
  dispatcher first looks for an exact `(taskId, toolName, args)` match whose durable lifecycle is
  `WORKER_RESTARTED -> COMPLETED`. It returns that first-writer result without emitting a second
  client request, preventing duplicate shell/edit side effects. The match is fail-soft, exact, and
  scoped to restart-fenced calls; it is not a general command idempotency guarantee.
- `V264__dedupe_local_hands_completed_events.sql` adds a partial unique index over
  `(session_id, action_id)` for `LOCAL_HANDS_COMPLETED` rows (deduping historical duplicates first),
  so retried result envelopes are first-writer-wins across JVMs. `LocalHandsStateService` reports
  whether the terminal insert was accepted; a duplicate is an expected idempotent retry.
- Every local tool transport route (`tool-results`, reconnect/status/disconnect and pending calls)
  requires PAT transport in addition to run read/write authorization; a same-user browser JWT is
  not a local connector. `GET /api/runs/{runId}/tool-session/reconnect-status` is the explicit handoff boundary. `CONNECTED`
  means the in-memory worker wait was rebound; `RESTART_REQUIRES_NEW_RUN` means durable action
  evidence exists but the JVM lost the provider future, so a returned tool result cannot resume the
  old worker. Persisted calls older than the remote lease are returned as `staleCallIds` and must
  not be replayed. Crash recovery now uses the persisted worker context/task checkpoint path: it
  binds a fresh remote session, marks old call ids `WORKER_RESTARTED`, and lets the resumed worker
  issue a new call from the last clean tool-response boundary. This is bounded checkpoint recovery,
  not JVM hot-resume; the old provider future is never claimed to be rebound.
- Streamed agent turns claim one durable `agent-turn:model-loop` operation. The terminal turn and
  usage/event evidence are persisted before `AgentTurnOperationLifecycle` completes the operation;
  failure or disconnect performs a fenced fail/cancel transition instead of fabricating a new
  lease. V355 adds the partial `(created_at,id)` index used by bounded stale-`STREAMING` recovery.
  Startup and scheduled recovery mark sufficiently old unfinished turns `ERROR` with
  `OUTCOME_UNCERTAIN`, append `STREAM_RECOVERED_OUTCOME_UNCERTAIN`, and request operation
  cancellation. They never replay a provider call. The default stale threshold is deliberately
  beyond the maximum 24-hour transport/reclaim horizon.
- Startup recovery reconciles persisted child sessions left in `RUNNING` after a JVM restart to
  `CANCELLED` and appends a `SUBAGENT_RECOVERY` event with `reason=SERVER_RESTART`. Provider calls
  and in-memory tool futures cannot be resumed across a process boundary; cancelling the stale
  child releases its reserved descendant budget and lets the parent request a fresh bounded child.
  Liveness is a lease, not an assumption: `SubagentExecutionService` renews the child heartbeat
  and the claimed LLM-operation lease every 30s for the whole execution (turn admission alone does
  not cover a long model round), and
  `AgentSessionStartupRecovery` only cancels a child whose lease has been unrenewed for 300s.
  **Known scope limit:** that sweep reads the whole `agent_session` table and has no owner/instance
  identity to fence on, so it cannot prove a candidate belongs to the booting JVM. A child whose
  owner is alive but wedged past the window is still cancelled; true node fencing needs a durable
  owner id plus lease token, which the current schema does not carry.

## Key Files

| File                                       | Purpose                                                                                                                                                                                                             |
| ------------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `OrchestratorController.java`              | Primary structured `/api/orchestrator/turn` endpoint for route/policy decisions plus explicit `/turn/confirm` for confirmed cloud-run submissions.                                                                  |
| `OrchestratorService.java`                 | Stable controller-to-service facade for structured turn decisions and explicit confirmed run submission; delegates persistence to `AgentSessionService` and keeps run creation behind `AgentRunSubmissionGate`.     |
| `AgentRunSubmissionGate.java`              | The only agent-session path allowed to create a new cloud run from a stored `CODE_RUN_REQUIRED` decision. It delegates BUILD admission to `CustomerRunSubmissionService`, including canonical project write authority, exact `selectedRepoIds`, idempotency, spend/key gates, and host-project org ownership. Session chat provider/model defaults never become run pins; only explicit confirmation route fields may pin a run, otherwise org-matrix/per-task routing applies. Local execution still fails closed because confirmation cannot bind a `localInstallationId`; clients must use normal local-run admission. Confirmed cloud submissions can carry `lowComplexityWorkerStartTier` so LOW tasks can start cheap without using a route-pinning model override. |
| `AgentActionArguments.java`                | Package-local typed-action argument helper shared by confirmed run submission and confirmation write guards.                                                                                                        |
| `AgentSessionController.java`              | REST surface under `/api/agent`: sessions, non-destructive archive/close, cursor-metadata transcript pages, streaming + recorded turns, action catalog, context resolution, gate decision cards.                    |
| `AgentSessionLifecycleService.java`        | Tenant-authorized, row-locked, idempotent `ACTIVE -> ARCHIVED` lifecycle. Rejects active streaming/local-tool/writer work and appends immutable closure evidence without deleting transcript/run/usage state.       |
| `AgentSessionHistoryService.java`          | Ownership-checked, transactional transcript reset used by the cross-surface `/sessions/{id}/history` DELETE contract; preserves session identity and usage audit rows.                                         |
| `AgentSessionService.java`                 | Session access checks, high-level orchestration, and API-facing service delegation.                                                                                                                                 |
| `AgentSessionReadService.java`             | Reads active/archived sessions, session events, and turn transcripts with ownership checks, explicit cursor/completeness metadata, DTO mapping, stored trace hydration, and latest linked-run summary hydration.     |
| `AgentSessionCreationService.java`         | Creates or reuses agent sessions with requested-id idempotency, project/run-scope validation, provider preference resolution, model access checks, and normalized session defaults.                                 |
| `AgentOrchestratorTurnService.java`        | Creates structured orchestrator turns: idempotent replay, request policy downgrade, project read check, turn persistence, trace event append, and session title/timestamp update.                                   |
| `AgentRunConfirmationService.java`         | Wraps confirmed cloud-run submission from stored orchestrator decisions: validates turn ownership, rejects non-run routes, enforces project write access, links turns to runs, and appends submission trace events. It preserves provider/model/cost-cap and non-pinning LOW-start confirmation fields. |
| `AgentRecordedTurnService.java`            | Persists legacy recorded turns from one canonical orchestrator decision; adapts that decision to the legacy DTO without a second classifier call, then writes the turn, title/timestamp, `INTENT` event, and response. |
| `AgentActionLifecycleService.java`         | Persists action planned/event/result records for local tool and terminal action audit trails.                                                                                                                       |
| `subagent/SubagentProtocol*.java`          | Persisted parent/child request-result protocol with idempotent child ids, versioned role contracts (read-only SCOUT/VERIFIER/REPRODUCER/REVIEWER/DOCS_SCOUT plus disabled-by-default IMPLEMENTER_V1), depth/child/turn/cost guards, explicit start, completion handoff, cancellation propagation, and single-writer reservation events. |
| `subagent/ImplementerMutationService.java` | Fail-closed single-writer mutation seam for CLI/VS Code only; validates feature flag, session ownership, local-hands surface, server-derived workspace scope, reservation, and the two allowed file mutation tools before dispatch. |
| `subagent/ImplementerWorkspaceScope.java` | Server-authoritative scope binder for the writer seam: derives the root from the session (run workspace or per-session sandbox), accepts only relative narrowing proven contained by `SafeWorkspacePath`, and refuses caller-supplied absolute host paths. |
| `subagent/ImplementerExecutionService.java` | Disabled-by-default bounded WORKHORSE IMPLEMENTER loop; binds the allowlisted read/edit/build/test tools, routes mutations through the reservation seam, persists checkpoints and terminal turn evidence, and releases the reservation on terminal paths. |
| `SubagentExecutionService.java`            | Executes persisted role-contract children through the read-only orchestrator policy and bounded `SpecChatService`/`LlmRouter` tool loop; records each model round, requires evidence for verification/reproduction/review/docs roles, propagates cancellation, and gates deterministic coordinator-triggered execution. |
| `SubagentOperationLifecycle.java`          | Renews the child-session and durable LLM-operation leases during a bounded child turn, then owns their fenced completion/failure transitions. |
| `SubagentTurnSupport.java`                 | Package-local role prompt, citation extraction, safe-error, and bounded result-capture mechanics for read-only child turns. |
| `AgentEventRecorder.java`                  | Appends durable action events with consistent ids, timestamps, turn/action scoping, and payload JSON fallback.                                                                                                      |
| `AgentRunEventBridge.java`                 | Mirrors typed task-wave and goal/continuation `RunEvent`s into active run-scoped `agent_action_event` rows so reloadable web/CLI/VS Code sessions can show the same run decision trail, including approved continuation actions (`CONTINUATION_ACTION` with `status=APPROVED`).                              |
| `AgentValidationReportEventBridge.java`    | Mirrors saved validation-report evidence ledgers plus conservative `runGoalDecision` proof into active run-scoped `agent_action_event` rows as `RUN_VALIDATION_EVIDENCE`.                                           |
| `AgentTracePayloadFactory.java`            | Builds orchestrator trace payloads with route, policy, prompt, cost-run-call, and message-hash evidence.                                                                                                            |
| `AgentContextResolver.java`                | Resolves local Git remotes/repo names to accessible linked projects without leaking unreadable project links.                                                                                                       |
| `AgentGateDecisionCardFactory.java`        | Builds plan-gate decision cards from `PipelineRun` plus project metadata and plan JSON; keeps task/risk/model fallback logic out of the session service.                                                            |
| `AgentGateReadService.java`                | Reads pending plan gates for agent clients: capped user-scoped list, single-run access guard, awaiting-approval status check, and card mapping.                                                                     |
| `AgentTurnReadModel.java`                  | Hydrates reloadable turn DTOs and idempotent orchestrator replay responses from stored trace events.                                                                                                                |
| `AgentTurnRecorder.java`                   | Creates initial `AgentTurn` rows with consistent sequence, transcript fields, proposed-action JSON, and status.                                                                                                     |
| `AgentStreamTurnStarter.java`              | Starts streaming turns: route decision, initial turn row, provider preference update, title update, and `STREAM_STARTED` trace event.                                                                               |
| `AgentStreamTurnLifecycle.java`            | Persists exact, uncapped assistant text plus UTF-8 byte/character/line/SHA-256 integrity metadata for completion, failure, and disconnect terminal states; usage and terminal action evidence remain separate. |
| `AgentStreamTurnRunner.java`               | Executes one SSE streaming turn after start and accumulates the complete assistant response for durable persistence. `TURN_TEXT` action evidence keeps a 16,000-character preview with explicit truncation, original size/line count, and full-content SHA-256 metadata. |
| `AgentStreamFailurePublisher.java`         | Maps projected-call, turn-budget, credential, and unknown stream failures into the canonical typed payload, then performs the ordered durable turn/operation/action settlement and final SSE publication. |
| `AgentTranscriptContent.java`              | Shared exact-content metadata and bounded event-preview contract; the PostgreSQL `agent_turn.assistant_summary` TEXT row remains authoritative. |
| `AgentTurnOperationLifecycle.java`         | Owns the fenced complete/fail/cancel transitions for the durable LLM operation claimed by one streamed agent turn. |
| `AgentTurnRecoveryService.java`            | Bounded oldest-first recovery for stale persisted `STREAMING` turns: records outcome uncertainty, never replays transport, and reconciles the matching operation cancellation under transactional locks. |
| `AgentTurnRecoveryScheduler.java`          | Runs stale-turn reconciliation at startup and on a bounded schedule; clamps the stale threshold beyond the maximum transport/reclaim horizon. |
| `AgentStreamTurnSupport.java`              | Package-local stream support policy: read-only tool allowlist (incl. `web_search`/`web_fetch`), conversation fallback, server-side attachment-block injection, and client-disconnect detection.                     |
| `AgentAttachmentService.java`              | Validates + extracts + sanitizes a chat upload (magic-byte type allow-list + Tika + `InputSanitizer` injection scan + `ContextSanitizer`), stores it, and builds the untrusted-delimited injection block for the turn. Audits accept/reject. |
| `AgentAttachmentStore.java`                | Redis-backed store (2h TTL) for validated, sanitized upload text keyed by session + attachment id, loaded server-side at turn time.                                                                                 |
| `AgentText.java`                           | Package-local string helper for repeated blank, fallback, trim, and path-leaf handling across agent-session services.                                                                                               |
| `AgentIntentService.java`                  | Typed intent router: deterministic safety/explicit-command guards first, then strict JSON natural-language classification through `LlmRouter.callText`; the effective session provider/model is passed into the classifier. Missing provider policy skips provider dispatch and uses the deterministic non-run classifier; malformed/unavailable output does the same. There is no implicit Anthropic fallback. |
| `AgentIntentDecisions.java`                | Package-local decision/policy construction and billing-impact mapping helper for deterministic route outputs.                                                                                                       |
| `AgentGuardIntents.java`                   | Package-local pre-routing guard for empty input, unsafe requests, and explicit no-edit/chat-only instructions.                                                                                                      |
| `AgentCodeChangeIntents.java`              | Package-local code-change router for local code tasks, missing-project implementation proposals, and confirmation-gated cloud-run proposals.                                                                        |
| `AgentNonRunIntents.java`                  | Package-local non-run router for terminal local actions, review/plan, vague mutation clarification, read-only code help, cost queries, and project resolution.                                                      |
| `AgentChatFallbackIntent.java`             | Package-local final fallback for ordinary chat; keeps the default route explicitly non-run.                                                                                                                         |
| `AgentIntentLegacyAdapter.java`            | Package-local compatibility adapter from orchestrator decisions to legacy `IntentDecision` DTOs used by older `/api/agent` clients.                                                                                 |
| `AgentIntentPatterns.java`                 | Package-local route vocabulary and matcher helper for deterministic local-action, read-only, lifecycle, unsafe, and mutation-request classification.                                                                |
| `AgentRunLifecycleIntents.java`            | Package-local run lifecycle router for approve/reject/cancel/list-gates commands; keeps lifecycle side effects out of code-run routing.                                                                             |
| `OrchestratorRoutingCorpus.java`           | Shared loader for the deterministic JSONL routing corpus used by tests and eval tooling.                                                                                                                            |
| `OrchestratorRoutingPromptCatalog.java`    | Shared prompt/schema catalog for provider-specific orchestrator routing prompt eval.                                                                                                                                |
| `OrchestratorRoutingPromptEvalRunner.java` | Optional live provider eval runner over the routing corpus; returns JSON plus a Markdown report artifact.                                                                                                           |
| `OrchestratorRoutingEvalController.java`   | SUPER_ADMIN operator endpoint for credentialed prompt-eval runs.                                                                                                                                                    |
| `AgentActionCatalog.java`                  | Static action catalog exposed to clients and future LLM intent prompts. One private action-definition source emits both descriptors and capability tools so surface/tier/billing metadata cannot drift.             |
| `entity/*`                                 | `AgentSession`, `AgentTurn`, `AgentActionEvent`, `AgentUsageLedger`.                                                                                                                                                |
| `dto/AgentSessionDtos.java`                | Shared DTO records for web/CLI/VS Code, including additive `AgentSessionResponse.latestLinkedRun*` fields for sandbox operator recovery.                                                                            |

## Migration Trail

- `V240__agent_session_protocol.sql` creates `agent_session`, `agent_turn`,
  `agent_action_event`, and `agent_usage_ledger`.
- `V242__user_preferred_ai_provider.sql` adds the shared account provider preference used by
  agent-session chat defaults.
- `V246__agent_session_run_scope.sql` adds `agent_session.run_id` and the run-scope index for
  reloadable `/runs/{runId}/agent` sessions.
- `V247__agent_action_event_action_id.sql` adds `agent_action_event.action_id` for reloadable
  action lifecycle correlation across permission prompts, local tool events, and action results.
- `V262__agent_event_replay_cursor.sql` adds a durable database-assigned `stream_sequence` cursor
  and replay index. `/events` remains the compatibility list; `/events/replay?after=` returns a
  cursor envelope for stream interruption and visibility-resume backfill. Both the initial snapshot
  and cursor delta are bounded to 500 response events; delta queries fetch one sentinel row and set
  `hasMore`/`nextSequence` instead of materialising the rest of a long-lived session.
- `V265__dedupe_local_hands_restart_events.sql` deduplicates historical
  `LOCAL_HANDS_WORKER_RESTARTED` transitions and adds a partial first-writer-wins index, so two
  JVMs observing the same stale worker cannot publish competing restart handoff records.
- `V356__agent_session_archive_and_transcript_integrity.sql` adds full-response integrity metadata
  to `agent_turn`, archive actor/timestamp/reason fields to `agent_session`, and lifecycle lookup
  indexes. Existing `assistant_summary` TEXT remains the complete authoritative response.

## Tests

- `AgentIntentServiceTest` pins the route matrix and billing/confirmation safety contract:
  explanation, review, planning, "find the bug", chat-only patch requests, local git actions, and
  destructive requests must not create cloud runs; explicit implementation can only produce a
  confirmation-required `create_cloud_run` proposal. Structured classifier tests must also pin
  ambiguous quoted mutation language, strict JSON success, malformed output, and unavailable
  provider fallback.
- `AgentIntentLegacyAdapterTest` pins legacy DTO compatibility for `interpret()` callers:
  cloud-run proposals map to `CREATE_RUN`, lifecycle actions map to gate intents, read-only routes
  map to legacy `CHAT`, and confirmation prompts/responses keep the old nullability contract.
- `AgentTextTest` pins package-local string helper semantics: `firstNonBlank` preserves original
  values, `blankToNull` trims, bounded trim appends `\u2026`, and path leaf extraction handles
  trailing slashes.
- `AgentActionArgumentsTest` pins typed-action argument extraction used by confirmed run
  submission and confirmation write-guard checks: null/missing values stay null, string values keep
  their original spacing, and non-string values are stringified consistently.
- `AgentIntentDecisionsTest` pins shared route-decision construction: action-required
  confirmations become policy confirmation gates, explicit policy fields are preserved, and
  billing-impact strings stay aligned with action types.
- `AgentGuardIntentsTest` pins pre-routing guard behavior: empty messages clarify, unsafe requests
  reject, and explicit no-edit/chat-only instructions cannot call the run API.
- `AgentRunLifecycleIntentsTest` pins lifecycle command routing directly: approve/reject/cancel
  require imperative command wording plus run ids and confirmation actions, list-runs/list-gates
  stays read-only, and approval-boundary wording inside code-run requests (for example "do not
  code until I approve") is not claimed by lifecycle routing.
- `AgentRunSubmissionGateTest` pins confirmed cloud-run delegation through the shared customer
  BUILD admission boundary, exact repository selection propagation, duplicate semantics,
  fail-closed local confirmation without connector binding, and propagation of
  `lowComplexityWorkerStartTier=LIGHTWEIGHT|WORKHORSE` as a normalized non-pinning run hint. A
  structural assertion forbids this gate from regaining a direct `RunOrchestrator` dependency.
- `AgentCodeChangeIntentsTest` pins the only code-run-producing branch directly: local tools yield
  `local_code_task` without run API access, project-scoped cloud runs require confirmation, and
  missing/blank project context cannot call the run API. It also pins the typed blocking contract:
  a missing project yields a non-confirmable `AgentActionContext` with `MISSING_PROJECT_CONTEXT` +
  `SELECT_PROJECT`, and a confirmable proposal carries the context on the action so it survives
  persistence and reload.
- `AgentIntentDecisionsTest` additionally pins the fail-closed `create_cloud_run` invariant: a
  proposal with no project context, with a blocked `AgentActionContext`, or with `runApiAllowed`
  false throws instead of producing a clickable-but-unexecutable proposal. It also pins that an
  `AgentActionContext` cannot simultaneously be confirmable and carry blocking reasons.
- `AgentNonRunIntentsTest` pins non-run routing around the code-change branch: local terminal
  actions, review/plan, vague mutation clarification, read-only code help, cost queries, and
  project resolution cannot call the run API. Web capability questions are also answered from a
  deterministic product contract: the agent can inspect linked context, propose a
  confirmation-gated remote run for a selected writable project, and follow plan/execution/evidence;
  the provider is not allowed to replace that contract with stale "execution happens elsewhere"
  copy.
- `AgentChatFallbackIntentTest` pins the default fallback route as `CHAT_ONLY` with no proposed
  action, no confirmation, and no run API access.
- `AgentIntentPatternsTest` pins route-vocabulary helpers directly: UUID/short-run-id extraction,
  read-only route precedence, vague-mutation target requirements, local git/shell action detection,
  and unsafe/no-edit phrase separation.
- `AgentRoutingCorpusTest` loads `src/main/resources/orchestrator/routing-corpus.jsonl`, a 456-row
  deterministic corpus covering read-only, plan/review, code-change, lifecycle, ambiguous, and
  unsafe prompts. Rows marked `forbidRun` must keep `policy.runApiAllowed=false`, and every
  `CODE_RUN_REQUIRED` decision must require explicit confirmation.
- Provider routing prompts under `src/main/resources/prompts/orchestrator/` deliberately classify
  summarize/explain/show/read/search/inspect requests over repo, project, or workspace surfaces as
  `READ_ONLY_CODE_HELP`, not `CHAT_ONLY`; this keeps read-only project help grounded without
  allowing a run to be created.
- `AgentSessionServiceActionLifecycleTest` pins stream-turn trace persistence: the structured route
  decision is stored before chat execution and includes policy evidence such as `runApiAllowed`.
  It also pins confirmed run submission idempotency, turn-to-run linking, and trace fields such as
  `promptVersion`, `calledRunApi`, `createdRunId`, and `policyDecisions`.
- `AgentRunSubmissionGateTest` pins that only stored, confirmed `CODE_RUN_REQUIRED` decisions reach
  `CustomerRunSubmissionService`; non-run routes and missing confirmation fail before shared BUILD
  admission.
- `AgentActionCatalogTest` pins surface/tier filtering and descriptor/capability metadata alignment
  so local-only tools stay out of WEB and action billing/confirmation fields do not drift, and pins
  `web_search`/`web_fetch` exposure on every surface.
- `AgentAttachmentServiceTest` pins the upload gate: clean text is accepted/extracted/stored, image
  and oversize/empty files are rejected, and an `InputSanitizer` injection hit propagates as 400 with
  no store write. `specchat/WebSearchChatToolsTest` pins the `web_fetch` SSRF guards (scheme,
  localhost/`*.internal`, loopback/link-local/metadata IPs), suspicious egress-query rejection,
  default-port-only enforcement, pinned-address handoff, content-type/length response guards, and
  required-arg rejection. External content now fails closed when `ContextSanitizer` throws;
  neither raw fetched content, malformed tool JSON, nor exception messages are echoed into the
  model envelope/log. The hostile canary regression pins that boundary.
- The docs-repository `tests/test_openapi_contract.py` gate pins that public agent-session,
  orchestrator, and managed-AI routes plus action-lifecycle schemas are represented in
  `executespec-docs/backend/reference/openapi.yaml`.
- `AgentSessionReadServiceTest` pins active-session pagination, latest linked-run summary
  hydration for session rows, archived-session inclusion/lifecycle metadata, owned-session loading,
  missing/forbidden session rejection, event listing, explicit turn-page continuation metadata,
  invalid-cursor rejection, and stored trace hydration.
- `AgentTranscriptDurabilityTest` pins exact complete/readback character, UTF-8 byte, line-count,
  and SHA-256 preservation at 50/125/150/250/500 lines plus responses above 60KB, while keeping
  action-event previews explicitly bounded.
- `AgentSessionLifecycleServiceTest` pins tenant authorization, idempotent archive evidence,
  transcript/run preservation, and rejection of active stream/local-tool/writer work.
- `AgentSessionCreationServiceTest` pins requested-id idempotency, ownership rejection, run-scoped
  project resolution, provider preference update, model gate calls, and run/project mismatch
  rejection.
- `AgentActionLifecycleServiceTest` pins planned-action event payloads, generic action events,
  result status normalization, touched files, verification payloads, and session timestamp updates.
  Terminal `ACTION_RESULT` retries are first-writer-wins: a Web disconnect followed by a CLI attach
  returns the original status/summary without appending a duplicate row (V272 partial unique fence).
- `AgentOrchestratorTurnServiceTest` pins structured turn creation, read-only permission downgrade,
  idempotent replay, conflicting turn-id rejection, project read checks, and trace event append.
- `AgentRunConfirmationServiceTest` pins confirmed run-submission wrapping: non-run rejection,
  linked-run idempotency, turn ownership rejection, project write checks, gate invocation, turn
  linking, and `ORCHESTRATOR_RUN_SUBMITTED` trace events.
- `AgentRecordedTurnServiceTest` pins legacy recorded-turn persistence: deterministic intent/route
  output, initial turn rows, title update behavior, null-request handling, and `INTENT` event
  append.
- `AgentEventRecorderTest` pins session/turn-scoped event metadata, payload JSON, and null payload
  handling for durable action events.
- `AgentRunEventBridgeTest` pins run-scoped action-event surfacing for typed task-wave and
  goal/continuation run events and verifies unrelated run events do not write agent-session
  records.
- `AgentValidationReportEventBridgeTest` pins run-scoped action-event surfacing for final
  validation-report evidence ledgers and verifies events without a run id do not write records.
- `AgentTracePayloadFactoryTest` pins route/policy/run metadata, deterministic prompt metadata,
  message hashes, policy decision evidence, and blocked-route fallback fields.
- `AgentContextResolverTest` pins Git remote normalization, nested repo-context fallback,
  inaccessible-link filtering, no-match reasons, and the null-request fail-safe for context
  resolution.
- `AgentGateDecisionCardFactoryTest` pins gate-card project lookup, task parsing, model fallback,
  summary/title fallback, and LOW/MEDIUM/HIGH risk inference from task count.
- `AgentGateReadServiceTest` pins capped pending-gate pagination, card mapping, `RunAccessGuard`
  use for single-gate reads, and non-awaiting gate rejection.
- `AgentTurnReadModelTest` pins turn read-model hydration from stored orchestrator traces,
  idempotent replay fallback when trace payloads are missing, and fail-soft handling of malformed
  trace payloads.
- `AgentTurnRecorderTest` pins next-sequence assignment, explicit/generated turn ids, transcript
  fields, proposed-action JSON, and initial turn status.
- `AgentStreamTurnStarterTest` pins stream-start route decisions, provider override/fallback,
  session title updates, initial `STREAMING` turn persistence, trace events, and returned
  `StreamTurnContext`.
- `AgentStreamTurnLifecycleTest` pins completion/failure/disconnect persistence, including usage
  ledger rows, terminal stream events, partial-summary retention, and the rule that disconnect does
  not overwrite completed turns.
- `AgentStreamTurnSupportTest` pins stream support policy: read-only tool allowlist,
  conversation fallback behavior, and client-disconnect detection.
- `SubagentChatToolsTest` pins eligibility fail-closed behavior, default legacy execution, strict
  batch schema/budget validation, structured partial batch results, and the feature-flagged
  coordinator audit lane.
- `OrchestratorRoutingPromptCatalogTest` and `OrchestratorRoutingPromptEvalRunnerTest` pin shared
  prompt schemas and fail-closed model-eval scoring without requiring live credentials.
- `OrchestratorControllerTest`, `AgentOrchestratorTurnServiceTest`,
  `AgentRunConfirmationServiceTest`, and `AgentSessionServiceActionLifecycleTest` pin the primary
  `/api/orchestrator/turn` service boundary, idempotent turn replay, read-only mode downgrade,
  `ORCHESTRATOR_DECISION` trace persistence, confirmed run submission, and the turn read model's
  route/reason-code hydration from stored trace events.
- `AgentSessionServiceActionLifecycleTest` also pins run-scoped session creation: `RunAccessGuard`
  is required, the run's project is persisted, and the response carries `runId`.

## Session replay tenant guard (2026-12-10)

Creation replay checks both owner and the effective organization supplied by the facade before
returning an existing session. `AgentSessionTenantPolicy` holds the tenant comparison shared by
reads and replay. Legacy null-org rows retain owner-only eligibility; reserved fixture IDs stay
rejected before lookup. Replay does not update provider preferences, models or persistence.
The historical terminal audit register referenced above is absent from this checkout; no audit
tag or terminal qualification is inferred from it. This change repairs session authorization,
without changing CLI/web DTOs or turn lifecycle.

## Atomic streamed-turn settlement (2026-12-10, repair batch 2)

`AgentStreamTurnLifecycle` requires an owning transaction (MANDATORY). Completion, failure and
disconnect load the turn using `AgentTurnRepository.findByIdForUpdate`, the same row-lock seam
used by recovery. The first committed transition out of STREAMING owns the turn update, usage
projection and terminal event in that transaction. Subsequent callbacks are no-ops, including
terminal events; committed cancellation cannot be overwritten by a late success/failure.
Completing back into STREAMING is invalid. A simultaneous race follows the committed winner;
this does not change the independent operation lease/cancellation protocol.

Event names/payloads and usage source identity remain unchanged. INCLUDED usage is not customer
billing. Historical ledger rows are not rewritten, and the existing nonunique usage source index
is unchanged: at-most-once projection is guaranteed by the locked turn transition, not a new
index. All writers must run the repaired protocol; mixed old/new writer deployment is unqualified.

`AgentStreamSettlementPostgresIntegrationTest` executes the real repositories, Spring transaction
proxy and owning migration subset (V240, V247, V262, V356) in a fresh isolated PostgreSQL schema.
It covers two-way/three-way races, committed-cancel replay, event-write rollback and mandatory
transaction enforcement. Run explicitly with Java 21:

```bash
mvn -Pintegration -Dtest=AgentStreamSettlementPostgresIntegrationTest test
```

By default it uses a disposable PostgreSQL 16 Testcontainer. A disposable local database can be
selected with `-Drepair.postgres.url=jdbc:postgresql://127.0.0.1:55439/executespec_repair_test`,
`-Drepair.postgres.user=repair_test` and `-Drepair.postgres.password=synthetic`. The local repair
qualification used PostgreSQL 18.1 because Docker was unavailable. This is transaction-boundary
qualification, not a full migration-chain, application boot, process-crash or live-provider test.

## History reset and writer workspace admission (2026-12-11)

Explicit history reset shares archive's session-row lock and live-work checks. Streaming turns,
client-owed tool results, writer reservations, active children and unfinished linked runs refuse
reset; archived sessions retain their transcript. Successful idle reset keeps its existing response
and spend-ledger preservation contract. Writer workspace IDs reject dot segments, and derived
session/run roots are checked for containment and symlink components before and after creation.
This does not turn the default-disabled implementer into client-side execution.

`ImplementerTurnLifecycle` now owns prepared and terminal turn/checkpoint transactions. It inserts
the STREAMING parent before the PREPARED event, preserves terminal/cancelled status under a turn
lock, and stores FAILED as a bounded state with diagnostic detail in the checkpoint. Preparation
and tool binding run inside the reservation-release scope. The migration-subset PostgreSQL fixture
covers FK ordering, event-write rollback, terminal replay and history-reset admission.
`ImplementerVerificationTracker` requires successful mutation receipts and concrete post-mutation
build/test evidence. A transport OK, nonzero build, unavailable test run, later write or stale result
does not certify completion. This seam remains disabled unless its existing flag is enabled.
