# Cost and LLM usage attribution

## Projected-call admission outcome (2026-08-02)

`ProjectedCallBudgetExceededException` retains scope, cap, spend, and projected next-call cost.
Agent streaming publishes typed `PROJECTED_CALL_BUDGET_EXCEEDED` pre-dispatch evidence with recovery
guidance rather than an opaque provider/platform error.

## Canonical contracts

- Managed-credit debit reconciliation compares canonical `key_source=PLATFORM` attempts only with
  `managed_ai_usage_event.source_type=PLATFORM`. Zero-charge BYOK analytics events are a separate
  cohort and must not appear as false `managed_only` discrepancies.

- `RunCostTracker` is the live in-memory accumulator. Token totals and call counts are `long`; use
  `RunCostTracker.saturatedInt(...)` only at a documented legacy INTEGER entity/DTO boundary.
  Active `RunDetail` reads may monotonically overlay a JVM-owned live snapshot over the persisted
  checkpoint; terminal detail always keeps the stored durable cost.
- `ProjectedCallCostAdmission` invokes
  `RunCostTracker.estimateConservativeCallCostUsd(...)` at `LlmRouter`'s last common pre-transport
  seam. It therefore prices the effective managed-AI or failover provider/model, not the worker's
  earlier requested route. The estimate is not an invoice fact: it prices input with 25% headroom
  at the uncached rate (including Anthropic's cache-write multiplier) and reserves the requested
  maximum output. Missing pricing returns an empty projection; callers retain observed-spend
  enforcement and must never reinterpret absence as a proven zero-cost call. Normal, salvage,
  terminal-finalizer, and critic worker requests carry the run/task ceilings through route changes;
  the default-off provider-backed history/tool compactors remain outside this slice.
- `run_step_usage` is the canonical physical-provider-attempt ledger. V243 created success-call
  rows; V283 adds durable execution-context, tenant, feature, actual key-source, status/error,
  attempt, latency, and safe provider-usage metadata fields. V293 adds immutable write-ahead
  intents, correlation/model-tier dimensions, logical/physical/parent attempt causality and exact
  managed-credit linkage. Failed retries, failover targets and provider-internal HTTP attempts must
  each write their own intent and terminal row.
- `EffectiveRouteProjection` is the only sanctioned way to answer "which provider/model actually
  served this run". It reads successful `run_step_usage` attempts and returns `LEDGER` (exactly one
  route), `MIXED` (several — a same-provider mix keeps the common provider and null model;
  cross-provider mixing keeps both null) or `UNATTRIBUTED` (no successful attempt). It never falls
  back to the requested route. Exact-route consumers still require `LEDGER`; a provider-only
  request may truthfully match a same-provider model mix. Consumed
  by `BenchmarkTrackingService` (V304 attempt attribution) and `BenchmarkGenerationService`
  (`GenerateResult.effectiveProvider`/`effectiveModel`/`routeAttribution`/`routeDiverged`).
- `EffectiveRouteProjection.distinctSuccessfulModels(rows)` /
  `RunEffectiveRouteService.distinctSuccessfulModelsForRun(runId)` (2026-08-05) return the
  distinct successful models in first-seen order with the same sentinel exclusion rules as the
  singular projection. They back the validation-report DTO's additive `modelsUsed` list so a MIXED
  run can report its full served-model set instead of one arbitrary model.
- `CostVisibilityPolicy` is also reused (2026-08-05) by `api/RunMapper.toDetail(run, tasks,
  viewer)` to gate the operator-grade `TaskSummary.continuationDecision.policy` subtree
  (ranking/candidate evidence). Non-privileged viewers receive an explicit withheld marker
  `{"included": false, "restrictedReason": "ORG_BILLING_ROLE_REQUIRED"}` — the RR-1552 shape —
  never a silent removal; the viewer-less overload (SSE `RUN_DETAIL` pushes) is fail-closed
  restricted.
- `RunEffectiveRouteService` is the single read seam over that projection: `forRun(runId)`,
  `forTask(runId, taskId)`, planner-phase `forPlanner(runId)` (outline + expansion + coherence;
  classifier excluded), reviewer-pass-only
  `forReviewer(runId)`, and `latestSuccessfulForTask(runId, taskId)` for the physical route that
  produced a continuation decision's terminal observation. Consumed by `RunTokenAttributor`,
  continuation policy, and `api/RunMapper`. Do not re-derive an effective route anywhere else.
- Approved-continuation verification uses `captureAttemptFence(...)` immediately before the retry
  and fence-specific worker/reviewer projections after it. The APPROVED continuation action stores
  its approval id, action, proposal digest plus `workerAttempt` / `reviewerAttempt` provider, model,
  call-index boundary, and physical-attempt ids. Publication walks tasks by stable task id and every
  APPROVED row by append order, cross-checks the latest immutable approval columns, and rehydrates
  every stored id from canonical `run_step_usage`; missing legacy identity, duplicate approval or
  proposal identity, reused physical-attempt ids, mixed/cross-run routes, or any earlier/later
  mismatch fails closed. A rejected/rolled-back approval is omitted from physical attestation only
  when its later `CORRECTION_RESOLUTION` row is bound to the same approval id/proposal digest and
  records equal before/after workspace generations plus evidence invalidation. Unbound legacy
  resolutions cannot suppress the gate. Publication never uses the whole-task or whole-reviewer
  projection, so old DeepSeek history plus an approved Grok correction remains exactly attributable
  instead of becoming falsely MIXED.
- **Which layer carries which route (C1, 2026-07-19).** REQUESTED / tier-resolved:
  `TaskOutcome.dispatchedProvider`/`dispatchedModel`, `agent_task.provider`/`model`,
  `pipeline_run.requested_provider`/`requested_model`/`worker_model`, `RunDetail.requestedProvider`/
  `requestedModel`, and `model_task_metric.provider`/`model_name`. EFFECTIVE / physically served:
  `run_step_usage.provider`/`model` (canonical), `agent_task.effective_provider`/`effective_model`/
  `effective_route_attribution` (V305), `benchmark_task_result.provider`/`model`/`route_attribution`
  (V304), `GenerateResult.effective*`, and the derived `RunDetail.effectiveProvider`/
  `effectiveModel`/`effectiveRouteAttribution`/`routeDiverged`. `model_task_metric` is the one
  remaining consumer still keyed on the requested route — see `router/CLAUDE.md`.
- `RunTokenAttributor` writes the V305 effective columns from the ledger and falls back to the
  requested route ONLY when the task has no successful attempt, in which case the attribution stays
  `UNATTRIBUTED` so an unproven fallback is never mistaken for ledger proof.
- Planner and reviewer phase attribution also uses the canonical ledger projection. A single
  physical route is persisted as the actual phase provider/model; a multi-route phase leaves those
  singular fields null rather than reporting the originally requested route as though it served
  every call. Legacy/no-ledger runs retain the requested-route fallback.
- Terminal run publication reconciles `pipeline_run.total_input_tokens`, `total_output_tokens`, and
  `actual_cost` upward from successful canonical `run_step_usage` rows. This is a raise-only floor:
  it repairs physical attempts persisted before an interrupted executor reached its normal
  in-memory attribution boundary, without replacing larger phase/task totals or double-counting
  replayed reconciliation.
- The run cost read model also raises terminal totals to the successful `run_step_usage` ledger.
  This covers post-terminal consumers such as Screens and Ask, whose calls occur after the pipeline
  snapshot was frozen. Null legacy cache/reasoning fields mean “not projected”, not numeric zero;
  aggregation must tolerate them and return the ledger totals rather than failing or under-reporting.
- Planning phase costs in that read model are also raise-only against known successful
  `planner.classify*`, `planner.outline*`, `planner.expand*`, and `planner.coherence*` step rows.
  A fail-closed hierarchical plan can terminate before its legacy phase snapshot is saved; the
  durable attempt ledger must still show where the planning spend occurred instead of reporting
  expansion/coherence as zero.
- `PlannerPhaseSplit` / `PlannerPhaseAttribution` own how pre-executor spend is booked (RR-1561).
  `RunOrchestrator` used to hand `attributePhase(PLANNER, …)` the WHOLE-RUN snapshot, so the smart
  classifier — which runs on every run, before the planner — was always booked to
  `planner_*_tokens`. The planner is now a delta from the snapshot taken when the classifier
  returns. The pre-planner remainder is NOT discarded: `attributePhase` also moves the run total by
  whatever it is handed, so the remainder is added back through `addTokens` and
  `plannerIn + prePlannerIn` still equals the whole-run input count.
- `RunCostEvidenceService.toCall` exposes `modelTier`, `attemptKind`, `physicalAttemptId`,
  `parentAttemptId` and `logicalCallId` alongside provider/model, so a consumer of
  `/api/runs/{id}/cost` can distinguish a same-provider retry from a cross-provider failover instead
  of inferring it.
- **Per-attempt `stepCalls[]` is a privileged surface (RR-1552).** It exposes which physical provider
  served each call, so it is emitted only to ORG_ADMIN/SUPER_ADMIN. For every other caller the array
  is withheld and the response carries `stepCallsIncluded=false`,
  `stepCallsRestrictedReason=ORG_ADMIN_OR_SUPER_ADMIN_REQUIRED` and `stepCallsTotal`. Those three
  fields exist specifically so a client can render "withheld" rather than "no calls" — omitting them
  and returning an empty array is the defect this replaced. Any new consumer MUST branch on
  `stepCallsIncluded` before interpreting an empty `stepCalls[]`.
- `provider_usage_raw_json` is a historical column name, not permission to store provider payloads.
  `RunStepUsageRecorder` may store only allow-listed numeric usage/cost metadata. Never store
  prompts, completions, tool arguments/results, request bodies, headers, credentials, or arbitrary
  provider JSON.
- Durable context attribution is exact and tenant-scoped: callers provide both
  `LlmRequest.llmExecutionContextId` and `llmExecutionScope`. Never infer a V282 context by
  `source_id`, `correlation_id`, or a synthetic run id. Transitional fallback may resolve only a
  real `pipeline_run.run_id` or `agent_session.id` primary key.
- `agent_usage_ledger` is a compatibility roll-up for agent turns, not the canonical provider-call
  ledger. Enterprise audit and FinOps queries start from `llm_usage_attempt_intent` and left-join
  the terminal fact so process loss remains visible.
- Intent persistence fails closed before provider transport. V298 stages the exact bounded,
  secret-free terminal fact in `llm_usage_terminal_outbox` in an independent transaction before
  canonical materialization. SHA-256 identity, a unique physical-attempt key, fenced leases and
  `SKIP LOCKED` claims let any JVM replay it exactly once without retrying a successful provider
  response. `LlmUsageRecoverySpool` is only the last resort when PostgreSQL cannot accept even the
  outbox stage; that directory must be shared/persistent for cross-node recovery during a total
  database outage, while the immutable intent remains the durable missing-terminal signal.
  Recovery artifacts use owner-only directory/file modes on POSIX hosts, malformed local payloads
  move to a `.dead` artifact, and the database outbox dead-letters after the bounded
  `executespec.usage-terminal-outbox.max-attempts` ceiling (default 8). Monitor health,
  last-success, local oldest-age and dead gauges distinguish fresh zeroes from a failed integrity
  sweep. Recovery logs expose only attempt id, opaque artifact basename and stable exception class;
  absolute spool paths, exception messages and stacks are forbidden and covered by captured canary
  tests.

## Enterprise audit surface

`GET /api/admin/analytics/llm-usage-audit?orgId=&from=YYYY-MM-DD&to=YYYY-MM-DD&timezone=IANA&page=0&size=100`
is own-org ORG_ADMIN or SUPER_ADMIN only. BILLING_ADMIN is deliberately excluded from physical
attempt details; the aggregate billing/cost-breakdown endpoints remain available to that role.
Dates are inclusive tenant-calendar dates converted to a half-open instant interval. The range is
capped at 366 days, page size at 500 and combined roll-ups at 500 rows. Multi-query JSON assembly
runs in Spring's read-only default transaction isolation. The previous per-request REPEATABLE READ
override exhausted the local PostgreSQL transaction contract on authenticated JSON/CSV audit reads;
the database/environment default now owns snapshot semantics (Phase-6 F14, fixed 2026-07-18).

The schema-v4 JSON report includes a paginated intent-first attempt list and a combined user x human
org/global role x provider x model x agent role x feature x project x run/session x key-source x
status roll-up. V301 snapshots the most-scoped project/org/global human role on the immutable
attempt intent before provider dispatch, so historical exports do not change after membership edits. Legacy attempts are
backfilled once at upgrade time. **V337 (RR-430)** adds
`llm_usage_attempt_intent.role_provenance` (nullable) recording HOW that role was obtained —
`CAPTURED_AT_DISPATCH` for every intent `RunStepUsageRecorder` writes going forward, and NULL legacy
rows read as `UNKNOWN` (surfaced as `user_role_provenance` in the report/CSV) so a
migration-reconstructed role is never presented with the authority of a true dispatch-time snapshot.
Pinned by `RunStepUsageRecorderTest`. Run and agent-session ids are
resolved only by exact tenant-scoped primary-key joins; no source-id guessing is allowed. A missing
terminal is returned as `MISSING_TERMINAL`/`PENDING_TERMINAL`, never silently omitted.

`GET /api/admin/analytics/llm-usage-audit.csv` accepts the same org/date/timezone filters and emits
at most 10,000 detail rows. It includes a UTF-8 BOM, RFC-4180 quoting, spreadsheet-formula
neutralization and explicit `X-Export-*` limit/truncation headers.

Failed attempts without numeric provider-reported/upstream/accounted cost metadata expose
`knownCostUsd=null`, `costStatus=UNKNOWN_PROVIDER_NOT_REPORTED`, and increment
`unknownCostAttempts`. Aggregate spend is named `knownCostUsdLowerBound`; never reinterpret a
provider-unreported failure as a proven zero-cost call.

The same rule applies to a successful response whose post-success price projection fails.
`LlmRouter` persists `costUsd=-1` as an explicit unknown sentinel; repository aggregates exclude
negative cost from `knownCostUsdLowerBound`, the cost API exposes `knownCostUsd=null`, and a durable
execution context with a dollar ceiling fails closed before authorizing another provider call.
Only unknown-cost SUCCESS rows close that dollar gate: failed transport attempts remain eligible
for the router's bounded retry. The run cost API exposes `physicalAttempts`, `successfulCalls`, and
`failedAttempts` separately because the backward-compatible `calls` field counts successful
responses, not all billable physical dispatch attempts.

Reconciliation uses `max($0.000001, 0.5% of canonical known cost)` and exact tokens when both sides
carry token facts. `pipeline_run.actual_cost_usd` is cost-only, so that comparison does not claim
token reconciliation. The managed-AI cohort is anchored to canonical physical attempts in the
requested window and joins each exact V293 `usage_event_id` projection regardless of a straddling
projection timestamp. Genuine managed-event orphans created inside the window remain
`comparisonOnly`; a counterpart outside the window is not falsely reported missing. Missing
projections remain incomplete/not-managed rather than being silently discarded.
Provider-invoice reconciliation remains `NOT_AVAILABLE_NO_PROVIDER_INVOICE_OR_REQUEST_IDENTIFIER`: V293 has no
provider invoice/export ingestion or durable upstream request/invoice id.

`RunStepUsageRecorder` emits `executespec.v2.llm.usage.persistence{result="failed"}` when the
canonical write fails. V298 also exposes pending/dead recovery gauges and critical alerts; the
database outbox scheduler can claim an expired lease and recover the exact fact on another JVM.
Prometheus loads `observability/alerts/executespec-enterprise-alerts.yml`. Alertmanager/pager
delivery, deployed multi-JVM process-kill/DB-denial qualification, a shared fallback directory for
total PostgreSQL outage, and ledger retention/partitioning remain release work.

## Plan-scaled formula estimate (P2 route-templated-estimate fix, 2026-08-05)

`RunCostTracker.estimateRunTierAware` — the formula fallback behind the org/route-scoped history
path — is calibrated to the ACTUAL approved plan, not a route template:

- Per-task worker bands are anchored to `harness/WorkerTierBudgetPolicy` budgets (expected
  provider calls ≈ the per-tier stagnation-warn threshold; output ≈ a small multiple of the
  per-call output cap): LOW 12k/3k, MEDIUM 64k/12k, HIGH 160k/33k input/output tokens. The former
  P75 bands (30k/200k/600k input) stacked with a flat 3.0× high multiplier and overshot observed
  single-task DeepSeek runs by 10-15×.
- The reviewer general and fix-build bands scale with the plan's complexity weight
  (LOW=1/MEDIUM=2/HIGH=3 per task), capped at the old 60k pessimistic ceiling, so a one-task LOW
  plan is not billed the review cost of a large multi-task plan.
- The high band uses a plan-scaled tail multiplier `min(3.0, 1.6 + 0.15×weight
  + 0.4×projectScoped + 0.2×(repoCount−1))`; small standalone plans sit near 1.75×, multi-repo
  project plans saturate at the unchanged 3.0 cap (`HIGH_MULTIPLIER`, still the legacy
  `estimateRun` multiplier).
- The low estimate is floored at `MIN_ESTIMATE_LOW_USD` ($0.005) so an unpriced route or empty
  plan can never present a zero/negative estimate at the plan gate.
- UNCHANGED: `buffered = midpoint × 1.20`, `credits = max(1, ceil(buffered/$5))`,
  `hardCapUsd = credits × $5` (so the platform cap keeps its $5 one-credit floor and a smaller
  estimate can never tighten the cap below that), userCostCap clamping in
  `integration/RunCostEstimatePersister`, and the BYOK exemption. V348 decision receipts bind the
  PERSISTED `pipeline_run.cost_estimate_high` at decision time; nothing recomputes the formula for
  replay comparison, so this recalibration affects only new runs' estimates.
- The estimate is a pure deterministic function of (provider, plan complexities, strategy,
  repoCount, projectScoped, model pin): the same plan reproduces the same estimate; two different
  plans on one route always differ. Pinned by `RunCostTrackerPlanScaledEstimateTest` and
  `RunCostTrackerEstimateStage1Test` (audit run 6024f510's $1.04 actual must stay inside the
  band).

## Historical cost estimation is tenant- and route-scoped (RR-1551, V372)

`CostHistoryService.estimateFromHistory` sets `pipeline_run.credits_charged` and tightens
`pipeline_run.hard_cap_usd` through `integration/RunCostEstimatePersister`, so the estimate is
derived exclusively from the submitting run's OWN org history on the same successful physical
provider/model route set. A validated voluntary
`user_cost_cap_usd` is already copied into `hard_cap_usd` on the initial run row before any
classifier or planner call; the estimate may only preserve or tighten that ceiling. This keeps the
customer cap enforceable and visible through `RunDetail.userCostCapUsd` even when planning fails
before an estimate exists. The `RunCostHistoryRepository` query requires org, strategy, requested
provider, exact route, repository count, task count, and canonical LOW/MEDIUM/HIGH distribution;
there is no shape-blind fallback that can borrow a many-task project's spend for a one-task approval
cap or a LOW-heavy cohort for a HIGH-heavy plan. V372 adds both fingerprints and upgrades historical
rows to schema v2 only when the successful physical-attempt ledger and real persisted task shape can
be reconstructed. Expected route fingerprints always include LIGHTWEIGHT because even SINGLE_SHOT
BUILD journeys make the title-summarizer call. New history records only COMPLETE runs with at least
one attributed successful route. A run with no `orgId` or
resolvable expected route skips history and takes the model-aware Stage-1 formula — a
global/model-blind pool is never a fallback. Before this fix the
P25/P75 band was computed across every organisation's observed `actual_cost_usd`, which both
mispriced runs across tenants and made foreign orgs' cost distribution reconstructable by varying
`planStrategy`/`provider`. V372's partial index leads with org, strategy, requested provider, route,
repository count, task count, task-complexity distribution, and completion time.

## Terminal usage and late work

`RunUsageRegistry` retains the same run/task accumulators after `RunCostTracker.finalizeRun`.
A bounded late provider response or repeated terminalization cannot reset token/cost ceilings or
lose earlier task usage. Retired populations expire after 24 hours without another recorded call;
hourly cleanup removes only retired entries. Active run populations are not time-evicted.
The physical usage ledger/outbox remains durable authority; its existing terminal materializer
raises persisted run totals for provider responses arriving after terminal status.

## Accounting truth and projection recovery (2026-12-10)

- `UsageAvailability` distinguishes provider facts from `EmptyUsage` and normalized placeholders.
  Native clients retain a numeric `usage_reported` marker after validating both token counters.
  `RunStepUsageRecorder` persists this numeric marker through the existing allow-list. Capability
  operations without a ChatResponse retain their separate existing accounting contract.
- Missing successful-response usage takes the existing post-success unknown-cost path: canonical
  SUCCESS with `costUsd=-1`, no managed-credit projection and no provider retry. The live accumulator
  is not mutated by fabricated zero counts. Context token ceilings also fail closed on explicit
  missing-usage successes; legacy rows without this new marker are not rewritten or guessed.
- OpenRouter owner-rate fallback changes the rate source only. Cache-inclusive wire input remains
  cache-inclusive; only direct Anthropic treats input as uncached input.
- `SuccessfulCostEvidence` owns successful known-cost predicates in Java, JPQL and SQL. Negative
  cost or zero cost with consumed input/output/cache/reasoning tokens remains unknown. Explicit
  measured zero tokens/zero cost remains known. Audit SUCCESS cannot fall through to accounted-zero
  metadata to contradict the canonical predicate. Failed-provider reported-cost handling is retained.
- Run-window reconciliation is indeterminate when a resolved run has attempt intents outside the
  window. Tenant-safe identity resolution is shared by the window and the outside-window existence
  check. Per-run/per-managed-event mismatches cannot cancel into an aggregate MATCH. Schema v4,
  filters, response fields, status vocabulary and tolerance policy remain unchanged. Large-history
  query/load qualification is separate from correctness fixtures.
- Normal V298 recovery now calls `materializeForProjection` to commit immutable canonical evidence
  while retaining PROCESSING, then performs raise-only terminal-run projection, then acknowledges
  the exact live lease in a separate transaction. Failure/crash before acknowledgment remains
  retryable on the existing outbox. Replaying projection cannot increment totals twice. Legacy
  `materialize` retains its canonical-only compatibility behavior; production outbox uses the
  projection-aware path. Retry/dead-letter limits and append-only facts are unchanged.
- No applied migration is modified. This changes future recovery behavior; it does not claim that
  existing deployed COMPLETED rows or historical all-zero facts have been repaired. No deployment,
  provider invoice validation or production backfill is included.
- Maintained qualification: `UsageAccountingPostgresIntegrationTest` uses owning V243/V283/V293/V298
  migrations, real Spring/JPA/JDBC transactions and the actual usage repository. Other module tables
  are dependency stubs; projection failures use a controlled raise-only callback. This is not full
  application schema boot or an actual process-kill/provider billing rehearsal.

### Review usage projection (B29)

`ReviewUsageProjection` is the shared canonical-ledger projection used by whole-repo and PR review
publication. Exact job identity joins reject unrelated or missing terminal records. It preserves
nullable usage and cost, including conservative legacy-zero handling, instead of consulting the
local accumulator. Review publication retains its existing job fence and staged payload format.
