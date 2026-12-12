# `agent/` — LLM agents + routing

## Plan-contract gate tiering — heuristic gates are advisory, not run-killers (2026-08-08)

The final plan-contract battery no longer fails a run closed over a heuristic natural-language
finding. `TaskExecutionBriefCompiler.compileExecutable` now partitions violations into three classes:

- **Class A — fatal (unchanged).** `structuralPlanContractViolations` (empty/null plan, description
  over `MAX_DESCRIPTION_CHARS`, >12 hard constraints after coherence), requirement ownership
  (`validateRequirementCoverage` — execution authority, with the deterministic
  `PlannerOwnershipRepair` backfill upstream), and source-route namespace drift
  (`PlanSourceHttpRouteGate`). These prove the plan cannot execute or violates explicit user intent.
- **Class B — deleted.** `PlanDatabaseInitializationContractGate` was removed: it re-checked the
  deterministic `PlanSafetyContractEnricher`'s own migration/`create_all` output in prose and
  false-positived on correctly-enriched plans. The genuine "task bypasses migrations with ORM/manual
  `create_all`" contradiction is caught more precisely by `TaskExpansionContradictionValidator`
  (constraint forbids create_all AND the description positively instructs it).
- **Class C — advisory.** Every remaining `PlanContractQualityGate` + semantic/cross-task heuristic
  (`advisoryPlanContractViolations`). These are surfaced to the worker as `ADVISORY (non-blocking):`
  hard constraints (budget-safe attachment) AND handed to the reviewer as a
  `PLAN_ADVISORIES_TO_VERIFY` block (`ReviewerRequest.planAdvisories`) instructing it to confirm or
  dismiss each against the ACTUAL generated code. Enforcement moves from unreliable plan-time
  prose-matching to execution-time code-checking — the same worker-writes/reviewer-checks mechanism
  that lets PATCH-mode benchmarks pass. Rationale: the heuristic battery false-positived often enough
  that a correct plan reached the gate only as a coin flip (a FastAPI/Alembic spec failed planning 5×
  in a row, then planned cleanly and passed 8/8 independent HTTP acceptance probes once advisory).

`PlanContractQualityGate.violations(plan)` and each gate's `addViolations` are unchanged — only the
compiler's TREATMENT of the output changed, so the gate-level unit tests still pin their findings.

## Enterprise-demo request hardening (2026-08-02)

`PlanDocumentedCommandContractGate` distinguishes real documented build/test commands from generic
framework-list prose. `LlmRouter` guarantees positive Anthropic `max_tokens`: explicit request
limits win, otherwise the registered limit is used with a bounded fallback. Verify without a live
Anthropic call.

## Streamed OpenAI-wire transport (2026-08-07, ships OFF)

`StreamingTransportPolicy` + `OpenAiWireStreamTransport` + `OpenAiWireStreamAssembler` add a
streamed path for the OpenAI-wire providers (OpenAI, OpenRouter, DeepSeek, Fireworks).

**Why.** A non-streaming call yields one bit of information and only when it expires, so "the model
is generating and will answer at 239s" and "the socket is dead" are indistinguishable until the
deadline. Dev run `350fd2fc` is what losing that bet looks like: three outline attempts, 240s each,
zero tokens either direction, twelve minutes to learn nothing. Streaming replaces one deadline with
time-to-first-token (60s — the only signal that separates "not answering" from "answering slowly"),
a deliberately loose 180s inter-chunk backstop (Anthropic documents real gaps while a model emits
tool input, and every call here is a forced tool call), and a 900s total ceiling consumed only while
tokens actually arrive. `totalFor` may tighten to a caller ceiling, never widen it.

**What it does NOT buy.** Partial recovery. Tool-use blocks cannot be partially recovered, so a
stream that dies mid-tool is still a total loss of that call. This is FAST DETECTION, not credit.

**Design.** Streaming is a transport concern only: the assembler folds SSE back into the exact
non-streaming `chat/completions` shape, so `parseResponse` — which owns tool-call normalization, the
abnormal-finish gate and every billing field — is reused untouched. Tool `arguments` arrive as
partial JSON keyed by wire `index` and must be concatenated in arrival order; a malformed frame
fails closed rather than silently truncating them. `stream_options.include_usage` is required or
every call would look free.

**Shipping OFF (`executespec.llm.streaming.openai-wire.enabled`, default false).** Two things are
unproven: the 60s TTFT is reasoned rather than measured (no live call has gone through this
transport), and an interrupted stream reaches the cost tracker with no usage node — absent, not
recorded-unknown. Turning it on is an explicit decision backed by a live measurement. Gemini and
Anthropic transports are not written; their flags are placeholders.

## Prompt authority boundary (2026-07-18)

`PromptTrustBoundary` is the shared repository/project evidence wrapper. It normalizes Unicode
compatibility forms, removes zero-width delimiter tricks, strips cross-label delimiters, and
neutralizes Base64-encoded boundary closers. Repository, document, memory, report, build, diff,
tool-derived, and user-controlled payloads must remain `UserMessage`/tool evidence; only static
role/tool/output policy belongs in `SystemMessage`. The active run chat and project chat paths follow that separation.

> Last reviewed: 2026-07-13 (ExecuteSpec 2.0 release track).

All LLM-calling agents + the routing infrastructure for the V2 pipeline.

## Key files

| File | Purpose |
|------|---------|
| `LlmRouter.java` | Canonical native-tool-calling dispatcher. Routes Anthropic via Spring AI, Gemini via `GeminiNativeToolClient`, and OpenAI-wire providers through `OpenAiNativeToolClient` (OpenAI, OpenRouter, DeepSeek, Fireworks). Every physical attempt flows through `RunCostTracker` and the V283 canonical attempt ledger; failures are recorded before retry/failover with actual key source, attempt number and bounded error classification. Durable tenant attribution is accepted only as the exact paired `LlmRequest.llmExecutionContextId` + `llmExecutionScope`; never infer it from source/correlation ids. Bounded same-provider retries precede the **graduated multi-provider failover policy (V266)**, which walks the configured primary provider's exact YAML order after transient exhaustion while preserving BYOK boundaries; a provider without a `failover-order` entry has no cross-provider route. V275 exact-lock runs are checked against their durable requested provider/model before authorization and dispatch, force `strictProvider`, reject managed-AI model changes, and cannot enter cross-provider failover. Anthropic calls use a fresh deadline-bounded `AnthropicChatModel` per admitted physical attempt, with Spring AI retry limited to one attempt and no deprecated temperature default. |
| `AnthropicModelOptions.java` | Shared Anthropic request-option guard. Pre-skips `temperature` for `claude-sonnet-5`, `claude-opus-4-7`, `claude-opus-4-8`, and `claude-fable-5` model families and recognizes Anthropic's backtick-wrapped "`temperature` is deprecated" 400. Used by `LlmRouter`, system model config, testgen/API-test helpers, and accuracy assessment. |
| `AnthropicForcedToolClient.java` | **(RL-2026-05-059)** Forces an Anthropic tool call for the WorkerAgent Lever-B salvage when `LlmRequest.toolChoice="required"`. Bypasses `AnthropicChatModel` (no `tool_choice` in its options) → single-turn `AnthropicApi` POST with `ToolChoiceAny` + restricted tools (writeFile/editFile/completeTask) over a flattened transcript. Returns `null` on ANY failure → caller falls through, so it can't regress production Anthropic traffic + only runs on an already-failing zero-write salvage. |
| `OpenAiNativeToolClient.java` + `OpenAiMessageSerializer.java` | OpenAI-wire native-tool client — used by OpenAI, OpenRouter, DeepSeek, and Fireworks. The client owns transport, request policy, response parsing, and usage; `OpenAiMessageSerializer` owns Spring AI `Message` → chat-completions wire serialization, including media parts, tool-call ids/results, and DeepSeek `reasoning_content` round-trip. Supports per-call `baseUrl`, `apiKey`, `extraBody`, and read-timeout; all four routes propagate the request deadline, with native DeepSeek falling back to its configured 300s override only when the caller omits one. Output ceilings are provider-aware: native DeepSeek receives its supported `max_tokens` field, while OpenAI and aggregator routes retain `max_completion_tokens`; sending the OpenAI-only field to DeepSeek previously left the requested cap unenforced. GPT-5.6 requests omit unsupported `temperature` on both direct OpenAI and OpenRouter wires. Tool calls returned with an abnormal `finish_reason` are suppressed before dispatch while the response usage remains available for billing. |
| `GeminiNativeToolClient.java` | Gemini native-tool client — schema sanitization + thought-signature round-trip; implicit-cache prefix preserved. The provider-neutral `toolChoice` contract maps `required/none/auto` to Gemini `ANY/NONE/AUTO`, and the exact mode participates in explicit-cache identity/config so one mode cannot control another. Gemini 3.6 Flash / 3.5 Flash-Lite requests omit Google's deprecated sampling parameters and round-trip provider function-call IDs through subsequent function responses. **Explicit context caching** (RL-2026-05-059, flag `gemini.explicit-cache.enabled`, V225, default OFF): mints a `/v1beta/cachedContents` resource for the stable system+tools+toolConfig prefix, references it by name per call + OMITS those from the request body (Gemini 400s if `cachedContent` + system/tools/tool_config are both set) → prefix billed at the cache rate; keyed by SHA-256(model+systemText+toolsJson+toolMode+credentialFingerprint), fail-safe inline fallback on any mint/stale-cache 4xx. Records `cache_read_input_tokens` on every call. |
| `SmartClassifierAgent.java` | (LIGHTWEIGHT) Picks `PlanStrategy ∈ {SINGLE_SHOT, SMALL, MEDIUM, LARGE, LEGACY}`. Heuristic fast path (≤150-char tiny specs, no multi-feature keywords) returns at 0ms / $0; LLM verifier hits Haiku/Flash with the heuristic verdict as a hint. Its system message is fixed JSON-only policy; repository names, inferred project type and project memory are separately framed inside the user prompt. Redis cache 1h TTL keyed by `SHA-256(spec + sortedRepos + projectId)`. Always falls back to heuristic on parse / enum / timeout error. |
| `OutlinePlannerAgent.java` | (PLANNING) Two modes — `FULL_PLAN` (32k cap, single `submitPlan` tool call) for SMALL/MEDIUM; `SKELETON_ONLY` (8k cap, id/title/complexity/repos/dependsOn/type plus compact `meetsRequirements` ownership) for LARGE/LEGACY. Skeleton requirement allocation is validated before parallel expansion and retried once when invalid. The LARGE prompt and admission boundary share a 16-task cap: an oversized outline is never silently truncated because that can drop acceptance/setup work; `PlannerTaskCapPolicy` requests one complete coarsened re-emission and then fails closed if the provider still exceeds the cap. The retry must independently cover every requirement with only known IDs and no ownerless tasks; stale ownership from the rejected attempt is never unioned into the retry because that can make one task inherit unrelated domains. Each expander therefore receives only its owned/prerequisite requirement rows instead of repeatedly ingesting and independently reinterpreting the entire spec. Recursive EPIC decomposition carries the parent's exact requirement IDs/text and rejects child outlines that renumber, omit, or invent those IDs; fallback expands the parent through `TaskExpanderAgent` as one real LEAF rather than executing a title-only placeholder. SINGLE_SHOT bypasses the LLM via `synthesizeSingleShot`; `SingleShotSurfaceClassifier` deterministically preserves the requested runtime surface: CLI/library markers win before broad backend/server words (including negated constraints such as "do not create an HTTP server"), ordinary web-app/browser/UI language produces `STATIC_WEB` + `node-frontend`, and explicit API/backend/server language produces `HTTP`. Malformed native-tool JSON gets one bounded same-route schema-repair call (`planner.outline.schema-repair`); provider/auth/timeout failures are not retried by that lane. A failed SMALL/MEDIUM/LARGE planner terminates as `PLANNER_UNAVAILABLE`; it never collapses a nontrivial request into one LOW synthetic task. Both prompts (`outline-planner.md` + `outline-planner-skeleton.md`) are assembled through `PromptAssembler`, carry the planner security-rules include, and bias toward **single-responsibility / fewest-cohesive-tasks** (NOT single-file-per-task) to curb over-decomposition (RL-2026-05-011). Requirement extraction preserves operative semantics instead of weakening exact replay, response-field, public expected-version, or forward-migration contracts; initialization is explicitly not migration. Plans must not invent standalone OpenAPI/Swagger/auth/deploy/dashboard surfaces from generic "production-quality" wording. Focused maintained tests travel in the same task as production code; later test-only tasks are only for additional cross-cutting coverage. Task breadth is bounded to roughly two architectural layers plus focused tests so one worker does not inherit service, API, startup, specification, documentation, and the entire test matrix in one growing context. TDD mode keeps test-first work and implementation inside the same cohesive task; mirrored test-only then implementation-only tasks are forbidden except for genuinely cross-cutting suites, avoiding duplicate worker context and unstable task boundaries. Repository/workspace summaries, project memory/brief, retrieved docs, contracts, ADRs and PR-review comments are no longer interpolated into the system prompt; `PromptTrustBoundary` frames them separately as project-controlled `UserMessage` evidence while preserving the planner's `submitOutline` contract. |
| `TaskExpanderAgent.java` | (WORKHORSE) Per-LEAF dependency-wave expander. `submitTaskDetail` fills the description plus `additionalTouchesFiles` / `additionalHardConstraints` deltas; authoritative skeleton arrays stay server-owned and the task evidence states the exact remaining file/constraint capacities. Requirement ownership is closed at the outline: provider-emitted current or legacy requirement-ID arrays are ignored with structured warning counts and cannot broaden `meetsRequirements`. `TaskExpansionValueMerger` accepts file/constraint additions only inside their capacities and records provider overflow, pre/post-merge drops, authoritative drops, and truncation counts; legacy field names remain a warned compatibility fallback. Independent tasks in a topological wave use the expansion pool concurrently; consumers expand only after their declared prerequisites and receive those full established descriptions/files/constraints, preventing parallel tasks from inventing incompatible schemas or interfaces. The whole phase retains one 20-min wall timeout (LARGE/LEGACY); cyclic skeleton dependencies fail planning before cyclic consumers spend worker tokens. Production details include conventional focused test paths in the same task and preserve every semantic clause of cited requirement rows, including a real ordered/versioned migration rather than baseline initialization; disposable root smoke scripts are forbidden. Each expander also receives whole, untruncated original source clauses exactly mapped to its requirement IDs; when exact allocation is unavailable it receives the complete source, so outline summarization cannot erase a rollback, lifecycle, idempotency, producer, or ownership clause before expansion. A generated description over 4,000 characters is a repairable schema failure: one bounded same-route retry must return the complete brief inside the envelope, and a repeated oversize response fails closed rather than silently deleting instructions. Final consumer reconciliation repairs action-obvious save/update/deactivate route drift in descriptions and constraints, scopes response-schema fields to the matching resource, and regenerates its derived bindings on repeat normalization. Per-task failures fall back to title-derived LEAFs. TaskExpander and Coherence prompts load through `PromptAssembler`, matching the OutlinePlanner include/assembly contract. Workspace, generated plan and task content are separately framed as project-controlled `UserMessage` evidence; tool metadata no longer interpolates the generated task ID. |
| `PlanExpansionDependencyEnricher.java` | Pre-expansion, provider-neutral graph repair. Functional frontend skeletons gain cycle-safe dependencies on backend implementation skeletons; test/E2E skeletons gain dependencies on implementation tasks. Transitively redundant edges are then removed, retaining the nearest producer frontier so established contracts reach consumers without replaying every upstream task body. |
| `ApiResponseContractExtractor.java` | Resource-scoped response-schema selection used by the final producer/consumer gate; prevents fields from one response DTO leaking into sibling endpoint bindings in the same producer task. It also distinguishes compact lowercase typed-client helper inventories such as `get/post/patch/del` from real HTTP operation declarations. |
| `PlanApiArtifactOwnershipGate.java` | Fail-closed route ownership check at the final plan boundary. When a concrete backend router/controller artifact uniquely owns a resource, provider-authored implementation operations on another task are rejected; incidental read/verification mentions remain non-owning. Server-generated `API PRODUCER CONTRACTS` lines are mechanically relocated to that concrete owner before validation. |
| `TaskExpansionRouteContract.java` | Rejects one literal parameterized GET route assigned both collection and item semantics. Context is bounded by sentence/newline/semicolon/compacted Markdown-bullet delimiters so a repeated correct item route cannot inherit an adjacent collection route's wording. |
| `PlanApiContractReconciler.java` + `PlanApiQueryAligner.java` + `PlanApiProducerContractReconciler.java` + `PlanApiActionAliasReconciler.java` | Final provider-neutral API reconciliation. `PlanApiContractReconciler` owns consumer alignment, including unique-producer repair of legacy malformed consumer routes such as `/audit<int>&page=<int>` into the producer's public path and named query string; missing or ambiguous ownership stays malformed for the syntax gate. `PlanApiQueryAligner` owns query-syntax normalization and unsupported-query removal; explicitly labelled endpoint-local producer lists such as `query parameters: q, page, page_size` are authoritative. `PlanApiProducerContractReconciler` adds a missing consumer-required operation only to the unique backend route-prefix owner and persists that operation in authoritative hard constraints as well as bounded description text. Relative endpoints in backend `api/`, `routers/`, and `routes/` modules inherit the owned resource prefix; frontend `src/api/` client modules never become producers. Cross-cutting CORS/global-error/OpenAPI-metadata tasks also cannot become producers merely by repeating operation names; real router/controller artifacts remain authoritative. A backend task that names an exact public path without restating its method can own a consumer-required operation when it is the unique implementation owner, while resource-title/file inference remains read-only so mutations are never invented from a collection noun. Compact multi-router tasks may also declare Markdown sections such as **Warehouse endpoints** (`/api/warehouses`):; relative operations bind to the nearest preceding `endpoints`/`routes` section after all explicit and section prefixes are offset-sorted. Read-intent operations bind to the route-owning GET producer even when the same collection also has POST/create. PUT/PATCH item consumers with no exact producer bind to the sole same-path PUT/PATCH producer; GET and DELETE siblings do not compete. Explicit mutating action verbs or POST-style `operation=...` requests bind to a unique declared action suffix such as `/reserve` without treating lifecycle fields such as `reserved` as verbs; enum values inside GET query/filter contexts never imply mutation. Cancel and release remain distinct operations: a stale bare-path alias is rewritten only when the same frontend/test task independently invokes the unique canonical producer route; a release-only consumer never collapses onto cancel. Replacements are scoped to the extracted operation context and path-bounded, so fixing one collection occurrence cannot rewrite sibling item/action routes. A second requirement-backed query pass runs after method repair. Explicitly requested FastAPI `/openapi.json`/`/docs` reads are recognized as framework-provided rather than invented backend work. Keep this deterministic transport/schema repair outside provider prompts. |
| `PlanApiRouteIdentityContract.java` + `PlanSourceHttpRouteGate.java` | Stack-neutral parameter identity with namespace-exact producer routes before final reconciliation. Parameter names such as `:id`, `{id}`, and `{reservation_id}` compare as one path, but `/x` and `/api/x` remain distinct identities; the unique producer's exact spelling and namespace are copied into consumer and test descriptions/constraints. At executable-plan compilation, explicit source `METHOD /path` operations are compared with raw backend task evidence and an added/removed `/api` prefix fails before the plan gate and worker spend. The shared provider-free `ExactHttpConstraintParser` keeps explicit 405/Method Not Allowed acceptance negative: it is not a missing producer, while an executable task that declares that forbidden method fails closed. One mutating action exposed at both collection and item cardinality fails closed until one producer path is authoritative. A collection GET whose operation-local clause claims single-resource semantics fails with a missing-item-path diagnostic instead of being accepted as the collection route; detail wording for a different resource in the same UI paragraph does not contaminate that collection read. |
| `PlanDatabaseStackReconciler.java` | Mechanical database engine/driver closure. A task that explicitly selects SQLAlchemy `create_async_engine` and still carries a synchronous `sqlite:///` URL is normalized to `sqlite+aiosqlite:///`; the existing executable-contract reconciler then binds `aiosqlite` into the dependency-manifest owner. This does not select async for an otherwise synchronous plan. Bare aggregate-local `id` fields are excluded from cross-entity type comparison, while qualified fields such as `warehouse_id` remain strict shared contracts. |
| `PlanSafetyContractEnricher.java` + `PlanSafetyAuditSupport.java` + `PlanSafetyMigrationSupport.java` + `PlanContractQualityGate.java` + `CoherencePlannerAgent.java` | The deterministic provider-neutral pre-pass applies safety contracts before LIGHTWEIGHT model coherence. Explicit order states from the authoritative requirement override legacy reservation defaults (`DRAFT`/`COMMITTED` are supported), schema normalization emits that complete lifecycle dynamically without rewriting similarly named persistence columns such as `Inventory.reserved`, and canonical idempotency records reject/repair leaked business states outside `PROCESSING`/`COMPLETED`. Once the schema contract establishes `Order.status` or `Reservation.status`, exact dotted aliases in downstream descriptions and hard constraints are normalized to that same persisted field without rewriting another aggregate's `state`. One implementation task owns the IdempotencyRecord schema/migration; verification tasks remain consumers. When an outline puts a versioned “all tables” migration in an infrastructure scaffold before downstream domain schemas, migration ownership is moved to the final domain-schema producer and all earlier tasks are constrained to configuration/model work. `PlanMigrationOwnershipReconciler` closes `PlanScopeOwnershipReconciler` bindings before deriving revisions, recognizes requirements expressed as `migration`, Alembic, or “must migrate,” and therefore guarantees that a concrete model reassigned to a later task is present in that owner's `touchesFiles` and receives an ordered model-local migration after its prerequisite schema revision. A unique upstream schema/persistence task wins model-file ownership over a downstream service/API title, preventing reciprocal T2↔T3 assignments; stale generated sibling-owner corrections are removed from the owning brief instead of surviving as contradictory worker instructions. Required idempotency headers cannot become optional typed-client parameters, SQLite ownership uses one `BEGIN IMMEDIATE` serialization point without polling, and health/readiness polling in the same task is not confused with polling an uncommitted idempotency record. Browser E2E requirements that launch both real application tiers must drive business setup/workflows/assertions through Playwright UI interactions rather than direct API seeding. Their executable contracts use the plan's documented backend/frontend commands plus fresh isolated test state by default; Alembic, uvicorn, Vite, and `DATABASE_URL` are required only when the assembled plan positively establishes that FastAPI/Vite/Alembic stack. Requirement-derived immutable audit operations are bound consistently across producer/consumer tasks; one logical transfer produces one `TRANSFER` event rather than invented OUT/IN pairs, and a stock-mutation task cannot acquire the audit-history GET when a separate concrete audit router owns it. An explicit async database scaffold also resolves downstream “async or sync” alternatives to `AsyncSession`. Final producer/consumer validation derives HTTP methods, canonical `/api` paths, endpoint-local query parameters, and response fields from the current assembled plan. Impossible consumer `GET` mutations are corrected without allowing a collection `GET` to overwrite their method; missing operations are bound only to the unique backend router artifact owning that resource prefix, and unsupported prose-only query suggestions are removed. Natural hyphenated requirement prose is not treated as a literal schema identifier; one merged, bounded requirement-signal paragraph retains all existing and newly missing high-signal terms, renders internal concept keys such as `exactly_once` as executable phrases such as `exactly once`, and preserves underscores on literal schema fields. HTML control wording such as “text input or select” is not misclassified as an unresolved technology choice. SQL `SELECT` queries, including `SELECT FOR UPDATE`, are excluded from the unresolved-choice language check unless they explicitly select an implementation stack or strategy. Cross-task scope validation requires a mutation verb to govern the mentioned artifact directly, so compacted read-only references such as “use the session from database.py” and “env.py already configures” do not become false ownership conflicts. Router-artifact ownership wins over incidental endpoint mentions. An unowned frontend aggregate read composes declared collection producers client-side, and an unowned requirements-file install is rewritten to the plan's actual pyproject location. Shared-schema field parsing accepts optional object/list wrappers and explicit multiline bullet declarations without dropping fields; exact model/DTO names are compared across tasks so identifier substitutions and collapsed multi-reference fields fail before worker execution. The gate rejects unresolved implementation choices, clause-local incompatible lifecycle claims, divergent explicit shared-model fields, async/sync database drift, and unmapped `state`/`status` vocabulary. Duplicate task-level contradiction findings are reported once with their task ID rather than repeated as an unattributed global violation. When a task claims one global nested HTTP error envelope, `PlanGlobalErrorEnvelopeGate` also requires its handler owner to cover framework HTTP and request-validation exceptions, rejects backend producers that still promise raw `{detail: ...}` bodies, and requires frontend consumers to use the shared client's normalized error boundary instead of reading raw or nested wire fields directly. Test assertions that merely verify persisted fields do not masquerade as schema definitions. `patchPlan` supports bounded exact `REPLACE_DESCRIPTION_TEXT` repairs. If deterministic final validation still reports contradictions, `RunPlanningCoordinator` performs one same-provider targeted coherence repair and validates again; a second failure remains fail-closed before worker spend. The repair keeps the assembled plan byte-stable and appends validator findings after it as bounded untrusted evidence, preserving the reusable prompt prefix and preventing transient findings from leaking into `planSummary`. Post-coherence normalization bounds every task description at 4,000 characters while retaining explicit binding paragraphs; its sentence/newline boundary search is strictly inside that envelope, so a delimiter at offset 4,000 cannot leak a 4,001st character past the fail-closed validator. Workspace and assembled task content remain `PromptTrustBoundary` evidence, never system authority. |

Model ownership closure uses the same unique upstream schema/persistence owner in normalization and
semantic validation. Stale generated `MODEL OWNER CONTRACT` rows, imported-from-sibling prose, and
downstream wrapper/re-export ownership instructions are removed when a concrete model artifact is
returned to that owner; a generic resource noun in an API title cannot override that decision.

Optional `Idempotency-Key` contradictions are detected clause-locally and deterministic repair
rewrites both the expanded description and hard constraints. A typed remaining expansion rejection
survives hierarchical coordination so the durable sanitized failure evidence names the exact task
and violation rather than projecting a provider outage.

Before that targeted provider repair, `RunPlanningCoordinator` performs exactly one additional
bounded normalize/compile/revalidate stabilization pass and skips provider spend when it clears the
findings. Remaining triggers are logged as a secret-redacted, single-line, count/length-bounded
summary. Coherence telemetry calls the combined deterministic-plus-model count “repair operations,”
not model patches.

`PlanModelOwnershipReconciler` preserves schema fields while changing a non-owner's model-definition
block into an explicit consumer contract bound to the unique model/entity artifact owner;
`PlanContractQualityGate` remains the stack-neutral fail-closed backstop for unresolved ownership
drift. Its focused package-private `PlanLifecycleValueContractGate` collaborator parses
conjunction-separated values from both “values are exactly” and “lifecycle is exactly” contracts,
then binds each explicit `Entity.status/state=value` assertion to that entity. A release state on
one aggregate therefore cannot be attributed to another aggregate
mentioned in the same sentence. Unqualified request/process/test status prose is never attributed
merely because a canonical entity appears elsewhere in the clause, while an explicit invalid
`Entity.status/state=value` assertion and a genuinely undeclared compound state still fail closed.
An unqualified natural-language transition (`status becomes/changes to X`) also fails generically
when `X` belongs to no declared lifecycle; it is never assigned to an entity by proximity. A
lexically explicit non-domain subject such as `request status becomes PROCESSING` remains outside
the domain lifecycle gate.

The final gate also parses compact Markdown model declarations and TypeScript object aliases,
rejects foreign model-definition claims and SQL updates to fields absent from the canonical model,
and validates explicit `XRepository (from Tn)` references against the named producer. Model-local
status sections must agree with the canonical lifecycle even when their values are not repeated in
an endpoint contract. Route inventories fail on unbalanced code spans, duplicate operations, or
mixed versioned namespaces; documented test commands fail when their target is unowned, their
pytest token is malformed, or their frontend/backend origin variable contradicts the plan. Worker
briefs containing a synthetic compaction-omission marker or a dangling numbered step are rejected.
A task that both requires migrations and positively instructs runtime `create_all` initialization is
now flagged by `TaskExpansionContradictionValidator` as an advisory (2026-08-08 gate tiering) rather
than a hard rejection — the dedicated DB-init contradiction gate was deleted for false-positiving on
the safety enricher's own output.
`CoherencePlannerEvidence` deduplicates repeated exact constraints only in the coherence prompt by
pointing later copies to the first task; persisted worker constraints remain byte-complete.

An explicit single/consolidated Alembic owner is authoritative regardless of task order:
`PlanMigrationOwnershipReconciler` removes later sibling numbered revisions even when model scope
was reassigned. Migration-directory metadata such as `.gitkeep` and `__init__.py` never qualifies as
a revision; an explicit owner without a concrete revision receives `001_initial_schema.py`.
Concrete model/entity files, page files, and versioned migration files are exclusive implementation
artifacts; final validation rejects any exact path still assigned to multiple tasks.
Plain “create/define X model” prose is subject to the same unique model-file ownership gate as bold
schema blocks. When the assembled plan establishes an async SQLAlchemy runtime, seed/bootstrap/data
fixture tasks that explicitly use a synchronous `Session` fail closed before worker execution.
`PlanPersistenceFieldUsageGate` also compares concrete cross-task SQL `UPDATE ... SET` fields with
an explicit named table/model field declaration, so a service cannot silently mutate undeclared
storage columns such as an alternate stock vocabulary. Cross-task persistence declarations with a
shared semantic entity stem and at least 75% field overlap fail as near-duplicate aliases, preventing
parallel `AuditEvent`/`AuditLog`-style models unless the plan declares distinct ownership.

`TaskExecutionBriefCompiler.ExecutablePlanContractException` is the typed final-boundary rejection
used for empty plans, unknown/duplicate requirements, worker-brief overflow, null tasks, and final
contract violations. `RunOrchestrator` persists and projects exact rejection evidence only for that
type; an unexpected compiler/runtime exception remains a generic planning failure and cannot be
turned into `PLAN_VALIDATION_REJECTED` by manufacturing an exception-message prefix.

`PlanSharedFieldContractGate` treats a bare local `Props` declaration as component-scoped rather
than a globally shared schema. Component-qualified props types and explicitly
shared/exported/reused `Props` contracts still receive cross-task field-drift validation.

Release-critical semantic reconciliation additionally follows the IdempotencyRecord schema actually
established by its producer even when the requirement omits exact-replay keywords; it does not
impose those names on a different replay model. Consumer-alias repair is field-specific: the
normalizer may replace `idempotency_key` only when the producer proves `(key, scope)`, and may
replace `scope_hash` only when the producer proves `request_body_hash`; proof of either half never
authorizes invention of the other. A stale `PENDING row/record exists` replay sentence is rejected
against the canonical `PROCESSING`/`COMPLETED` lifecycle; normalization removes it when an explicit
`COMPLETED` replay branch already exists, otherwise changes only the proven lifecycle state without
inventing schema fields. Scope ownership also rejects `/models/` paths explicitly described as
service-layer files, including grouped paths such as `models/{warehouse,product}.py`, and does not
emit owner bindings from that contradictory evidence. Verification-worded requirements retain their
high-signal terms in a verification owner, so an implementation task's mention of rollback cannot
hide its loss from an acceptance suite. The last normalization boundary reruns
`PlanExecutableContractReconciler`: real-server subprocess fixtures receive a stack-neutral bounded
readiness contract, global canonical-error owners cover framework HTTP and request-validation
paths, and incomplete Playwright bindings are replaced with one runner-consistent lifecycle,
isolation, readiness, and teardown contract. Black-box instruction canonicalization and the worker
brief compactor recover explicit `(binding)` boundaries even when coherence flattened adjacent
markers without whitespace, so later description compaction cannot truncate the runner,
dependency, both process lifecycles, isolated state, readiness, or teardown contract.

`IdempotencyResponseSemanticValidator` is opt-in to explicit response semantics: when a task
distinguishes first execution from replay and names a replay marker/header, the first response must
omit that marker and replay must return the stored status and body with it. Generic idempotency
contracts that do not declare a marker remain valid.

`PlanBackendContractGate` also fails closed on runtime database-driver closure. A configured async
URL such as `sqlite+aiosqlite` or `postgresql+asyncpg` is executable only when the
dependency-owning task explicitly lists the matching driver; a runtime configuration mention is
not a dependency declaration.

Query reconciliation is two-phase: repair consumer methods/paths without stripping query fields,
then promote only requirement-backed fields against that repaired route, and finally align the
consumer to the producer contract. A contradictory mutation URL on a clearly read-oriented
frontend/test task can bind to a GET route only when the title or an exact-path constraint resolves
to one unique GET operation; exact/action/context-specific producer matching runs before the
task-wide read fallback, so a read-oriented page cannot erase its own valid mutation route.
Route-specific contradiction repair additionally requires the task's exact path authority and
domain evidence to favor the GET producer over the current consumer. Ambiguous or
mutation-oriented tasks remain fail-closed.
`PlanApiReadIntentResolver` owns that bounded read override.

`PlanApiTypedClientActionResolver` aligns compact typed-client action functions with their declared
mutation routes. Function/endpoint inventories are matched in order, bounded verb/noun aliases
cover adjustment, reservation, cancellation, deactivation, commitment, and transfer routes, and
resolution requires one unique producer; ambiguous aliases remain unchanged for the final gate.
`PlanApiFrameworkRouteSupport` owns the FastAPI OpenAPI/docs exemption. It requires positive
route-specific authority for `/openapi.json` and `/docs`, and rejects negated, disabled,
custom-routed, and OpenAPI-file-only evidence rather than treating generic framework selection as
runtime-route authority. Only after those checks pass, consumer references to FastAPI's prefixed
defaults (`/api/openapi.json` and `/api/docs`) are canonicalized to the actual root routes.

`PlanFrontendApiCallSiteNormalizer` keeps frontend HTTP and typed-client call sites relative when
the assembled plan explicitly establishes a shared `baseURL: '/api'`; backend/public producer
contracts remain canonical `/api/...`, preventing generated `/api/api/...` requests.
`PlanE2eToolchainGate` rejects a browser-test task that mixes Python pytest/`.py` Playwright
artifacts with Node Playwright package/config artifacts, and rejects assigning Node's `webServer`
configuration to `conftest.py`. One runner must own a matching dependency and executable script,
but ordinary backend pytest files owned by a broad scaffold task do not count as Python
Playwright evidence unless the Python artifact is browser/E2E-scoped or `pytest-playwright` is
explicitly selected.
both application processes, a bounded readiness probe, a fresh/isolated `DATABASE_URL`, and
teardown. `PlanExecutableTaskGate` independently rejects blank descriptions and the
`(no description)` expander sentinel even when later safety enrichment prepended generic
constraints; titles, requirement IDs, and file lists are not sufficient worker instructions.
`PlanExecutableContractReconciler` closes the mechanically derivable side of those gates before
provider coherence: runtime URL drivers are declared by the actual dependency-manifest owner,
subprocess HTTP fixtures gain bounded readiness, incomplete Playwright tasks receive one
runner/dependency/script/process/isolation/teardown contract, and final page tasks take ownership
of the scaffold router artifact needed to replace their placeholder routes. It also resolves an
explicit AsyncClient/TestClient choice to `httpx.AsyncClient` only when the assembled plan already
establishes an async stack, completes exact-path constraints from action routes already declared
by the same task, closes title/domain file ownership before stripping stale foreign-file mutation
instructions, and leaves unrelated implementation choices unresolved. These repairs are
idempotent and provider-neutral; project-specific contract decisions still fail closed for
coherence rather than being invented.
`TaskExpansionRouteContract` also performs a bounded final repair for a literal parameterized GET
route that the provider declared twice with opposite item/collection semantics: the first exclusive
cardinality declaration is authoritative, only later contradictory clauses are removed, adjacent
operations are preserved, and uncertain contexts remain for fail-closed validation.
`PlanPythonNamespaceLayoutReconciler` resolves only marker-only Python package/module collisions.
When `x.py` coexists solely with `x/__init__.py`, the monolithic module remains canonical, marker
ownership moves to the parent `__init__.py`, and a binding forbids the shadow package. A `base.py`
is marker-only only when every task owning that exact path explicitly calls it an empty/no-runtime
package marker; filename alone is never proof. A package containing a substantive `base.py` or any
other concrete implementation module is never rewritten and remains a strict collision for the
final gate. Detection is case-insensitive but emitted filesystem paths preserve their original
case.
Scope ownership treats package initializers and model/entity registry barrels (`__init__`,
`index`, `barrel`, `package-info`, and `mod`) as shared integration metadata rather than exclusive
domain implementations. Concrete model/entity modules, page components (including page entrypoints),
and versioned migrations remain single-owner artifacts and still fail closed on duplicate task
ownership. A narrow sequential page-composition hand-off is not treated as competing ownership:
every later page-touching task must directly depend on the prior owner and explicitly name that
exact task in an `owned by Tn` clause. Missing dependencies, implied integration, wrong owner IDs,
and every model/entity or migration duplicate remain fail-closed.
`TaskExecutionBriefCompiler` preserves both the final superseding paragraph and any earlier
provider-neutral executable Playwright/readiness/dependency contract when it compacts an oversized
worker brief. A later requirement-signal paragraph therefore cannot truncate the dependency,
runner, application-process lifecycle, readiness, isolation, or teardown instructions that the
final E2E quality gate requires.
`PlanFrontendRouteBindingGate` compares placeholder routes declared by a frontend scaffold with
later final page artifacts. A final page may own its App/router update, or one explicit non-scaffold
integration task may own the shared router and name every component-to-route binding. The gate
reports only bindings left unresolved by both ownership paths, including detail/create routes
derived from the declared collection route.
When a compact backend task has no single filename-derived router prefix,
`PlanApiProducerContractReconciler` may still own a missing consumer read through its
uniquely-matching declared route family; this fallback never invents mutations. The normalizer
reruns consumer binding after adding that producer operation so producer and consumer authority
converge in one pass rather than requiring a second normalization cycle.
`PlanCrossStackIdentifierTypeGate` compares identifier declarations by canonical entity and field
across Java/Python backend response shapes and TypeScript interfaces/type aliases. Backend UUIDs
may serialize as frontend strings, but a numeric frontend identifier for the same resource field
fails closed; unrelated entities' generic `id` fields are never conflated.
| `PlanExpansionDependencyEnricher.java` | Adds producer-first expansion edges without domain constants. Frontend feature consumers expand only after domain-relevant backend producers inferred from their outline titles/artifacts; frontend shells do not ingest every backend contract. Test-only tasks expand after preceding implementation tasks only. Later packaging/documentation tasks are never made prerequisites of an earlier E2E task, and cycle checks observe edges added earlier in the same enrichment pass. This bounds both contract invention and expansion prompt growth. |
| `PlanScopeOwnershipReconciler.java` | Closes concrete model/page/migration ownership before execution. Model-focused dependency tasks retain explicitly named model artifacts instead of losing them to downstream service/API titles; reassignment removes stale generated owner constraints. Pages remain exclusive except for an explicit dependency-ordered `owned by Tn` composition hand-off; models and migrations never receive that exception. |
| `WorkerAgent.java` | **→ relocated to `engine/WorkerAgent.java` (Phase 4, RL-2026-05-052).** Still WORKHORSE-tier (mapping below unchanged); see [`engine/CLAUDE.md`](../engine/CLAUDE.md) for the worker loop. (per-task tier — LOW=LIGHTWEIGHT / MEDIUM=WORKHORSE / HIGH=PLANNING) Sequential multi-turn loop. Native tool calling end-to-end via `LlmRouter`. `CompleteTaskTool` terminates. **One progress signal** (RL-2026-05-005): `itersSinceProgress` → one UserMessage nudge at `progressWarnAfter` (also on a text-only stop), force-terminate at `progressForceAfter`. **Lever B** best-guess salvage on iter-limit / budget-exceeded / progress-force when nothing was written. Snapshots conversation to Redis every 5 iters via `ContextStore`. |
| `PatchAgent.java` | **Deleted in ExecuteSpec 2.0.** PATCH-mode single-task codegen is owned directly by `engine/CodeGenEngineImpl`, which loads `prompts/patch-agent.md`, applies provider patch fragments, sets per-provider iter caps, scopes the test-verification gate, and toggles the common critic/VBC flags before calling `WorkerAgent` directly. |
| `PlanStrategyCircuitBreaker.java` | Redis-backed. 5 consecutive failures → 1h open → ladder degrade LEGACY → LARGE → MEDIUM → SMALL → legacy. Fail-open on Redis errors. |
| `PlanStrategy.java` + `ClassificationResult.java` + `Plan.java` + `PlannedTask.java` + `RequirementSpec.java` | Plan data types. `RequirementSpec{id, text, kind}` (FUNCTIONAL / NON_FUNCTIONAL / TEST / CONSTRAINT) — every task cites which IDs it covers via `meetsRequirements`. |
| `requirement/RequirementIrDocument.java` + compiler/validator/codec + `entity/RunRequirementContract` + binding/evidence services | RI-P1 schema-first contract. V345 adds the immutable exact-source/exact-plan artifact, V346 exact binding, V347 atomic gate opening, and V352 permits an exact structurally valid BLOCKED artifact to open a visible pending ENFORCED gate while approval remains restricted to BOUND/READY/zero blockers. `RequirementIrApprovalCompatibilityRegistry.projectFrozenVersion` validates canonical identity, persisted summary and structure before returning a version-neutral secret-free projection; frozen V1 validation deterministically adds any derived blocker codes missing from an older persisted issue ledger so the approver still sees why approval is unavailable. It never exposes the retained wire codec. `RequirementGateEvidenceService` cross-checks run, gate, contract, source, plan, artifact, and bound identities for guarded run/execution reads and fails closed on corruption or unsupported versions. Pending schema-v1 approvals still route through the frozen V1 wire DTO/validator. Enforcement remains inactive by default and no provider call or prompt mutation occurs. |
| `PlannerOutputUtils.java` | Static helpers: `parsePlanFromArgs`, `validatePlan` (Validation v3 Pillar 1), `salvagePlanFromText` (Gemini pseudo-code recovery), `warnIfConstraintsUnderpropagated`, `cleanTitle`, `resolveProviderForTitle`, `truncate`. |
| `CompleteTaskTool.java` | Native termination tool — the worker calls it as a tool to end the loop. |
| `CostEstimator.java` + `RunCostEstimate.java` | Pre-plan cost estimate. V2 path uses `RunCostTracker.estimateRunTierAware` (see `cost/`). |
| `ApiKeyResolver.java` | Resolves API keys: user → org → system fallback. V237 adds user/org DeepSeek and Fireworks key lanes (`app_user.*` + `org.*`) alongside Anthropic/OpenAI/Gemini and org-only OpenRouter. `isOwnKeysMode(userId)` returns true when org is `OWN_KEYS` (drives the BYOK cost-cap exemption). |
| `RunKeyStore.java` | **Deleted 2026-07-19.** The unused JWT-secret-derived Redis credential cache was removed; V282 dispatch reloads current credentials by exact tenant context. |
| `executioncontext/LlmExecutionPolicyFactory.java` | Creates idempotent secret-free run, agent-turn, project-job and explicit platform-internal route snapshots from authoritative tenant policy. |
| `executioncontext/LlmExecutionDispatchGuard.java` | Reloads V282 plus current credential provenance before every physical attempt and enforces allowed provider/model, exact pins, failover, key source and durable budgets. |
| `RunKeySourceModeResolver.java` | Transitional compatibility seam used only when V282 enforcement is explicitly disabled. It is not the production dispatch authority. |
| `ByokContextUnavailableException.java` | Transitional compatibility failure for legacy pure-BYOK requests. V282 policy exceptions are the canonical fail-closed path. |
| `PromptAssembler.java` + `PromptAudit.java` | Composable prompt fragment system. Resolves `{{include:fragment}}` markers from `prompts/fragments/` + `{{VAR}}` substitutions. SHA-256 prompt hash → `prompt_audit` table. |

## Tier mapping (`application.yml agent-tier-map`)

| Tier | Agents |
|------|--------|
| PLANNING | OutlinePlannerAgent, ReviewerAgent, RepoArchitectureGenerator, ArchitectureDocGenerator, ProjectChatCompiler, PrReviewAgent, CodeReviewAgent |
| WORKHORSE | WorkerAgent, TaskExpanderAgent, TestPlannerAgent, TestWorkerAgent, ApiTestSuiteAgent, ProjectDocGeneratorService, ValidationReportGenerator, PromptOptimiserAgent |
| LIGHTWEIGHT | SmartClassifierAgent, CoherencePlannerAgent, ContextAgent, RunLedgerAgent, RunTitleSummarizer, ProjectChatCompactor, ProjectBriefService, TestReportGenerator, **ToolOutputCompactor** (in `tool/`, RL-2026-05-052) |

## Patterns

- **Native tool calling end-to-end.** No XML `<tool_call>` parsing in V2 — that was a V1 idiom. Strict JSON schemas on every `tool/` entry.
- **Sliding-window context:** first 2 + last 18 messages applies only to legacy non-tool callers that have not yet moved to the canonical text seam. The V2 `WorkerAgent` loop (`engine/`) keeps its FULL conversation history (no window); `ToolOutputCompactor` (default OFF, `worker.tool-compactor.enabled`) is the only worker-context compaction lever.
- **Token-cost control:** `readFile` full reads cap at 60KB/2000 lines, **head-first** truncation at a line boundary (byte-exact from line 1 so `editFile` matches; range reads untruncated — RL-2026-05-062, was a 5KB head+tail-with-a-hole), `shell` / `buildProject` 6k chars inline (`ToolOutput.budget` — full log spilled to disk + a `readFile` path).
- **Never call providers directly** — every production LLM call goes through `LlmRouter` (native tools or `callText`). Text-only compatibility callers that omit an output cap inherit the registered YAML model `max-output-tokens`, ensuring Anthropic requests always include the required `max_tokens` field while explicit caps remain unchanged.
- **Retry profile and pre-transport callback.** `LlmRequest.retryProfile` defaults to the unattended PIPELINE ladder; human-triggered bounded operations use INTERACTIVE, while optional post-run enrichment with a deterministic fallback uses AUXILIARY (two attempts, one 2-second backoff). Accuracy/report enrichment additionally pins a 60-second read cap and strict provider so it cannot hold terminalization through six provider windows or silently change the run route. `physicalAttemptStartedCallback` is process-local and non-serialized. Provider transports invoke it after durable attempt admission and local client preflight, immediately before socket I/O. It proves local provider dispatch began, not that delivery, execution, or charge occurred; callers must keep recovery copy conditional and must not use it as billing evidence. Standard Anthropic calls build one deadline-bounded `AnthropicChatModel` per admitted attempt with Spring AI retry disabled; only `LlmRouter` may schedule the next Anthropic attempt, so one physical-ledger row cannot hide multiple provider requests.
- **BYOK boundary fails CLOSED through V282 (§7 #2, 2026-07-17).** Every production `LlmRequest` carries an exact `LlmExecutionReference`. `LlmExecutionDispatchGuard` reloads the tenant-scoped immutable policy and current encrypted USER/ORG credential immediately before each physical attempt. Missing/stale/cross-tenant contexts, key-source changes, unkeyed providers, model/pin violations and exhausted budgets fail before transport. OWN_KEYS snapshots cannot contain PLATFORM sources. Failover and managed-AI model changes are re-authorized against the same snapshot, and `AvailableProviderResolver` derives candidates from V282/current credential provenance. Legacy mode checks remain only behind explicitly disabled execution-context enforcement.
- **Gemini credentials are header-only (2026-07-19).** `GeminiNativeToolClient` sends the current V282-authorized key through `x-goog-api-key` for generation and explicit-cache mint calls. Never put provider credentials in a URI query, log message or tracing attribute.
- **Worker progress signal (RL-2026-05-005):** ONE counter `itersSinceProgress` (consecutive iters with no `writeFile`/`editFile`) drives everything. At `progressWarnAfter` (per-tier `req.stagnationWarnAfter`, default `STAGNATION_WARN_AFTER_N=8`) inject ONE "PROGRESS CHECK" UserMessage — the same one-shot nudge also fires on a premature text-only stop (model emits a summary without calling `completeTask`). At `progressForceAfter` (default `STAGNATION_FORCE_AFTER_N=12`) force-terminate with `COMPLETED_BY_STAGNATION` (Lever B salvage first if nothing was written). UserMessage (not SystemMessage) so Gemini's implicit cache prefix stays intact. This replaced the old Lever A + Lever C + stagnation warn/force quartet.
- **gitCommit denied for the worker** — `ToolRegistry.bindForWorker(ctx)` filters it (auto-push happens at run-end via `ScmPushService.pushMultiRepo`).
- **Remote worker schemas are canonical, not compatibility catalogues.** A local-hands session advertises 25 one-name-per-capability schemas implemented by the released CLI runtime; Terminal-Bench advertises only the 11 canonical schemas implemented by its Harbor adapter. The 26 removed alias/stub schemas remain registered below the binding layer so an older persisted/in-flight tool call can still be dispatched, but they no longer consume every model turn or compete in tool selection.
- **Validation v3 Pillar 1:** `PlannerOutputUtils.validateRequirementCoverage` always enforces complete/valid requirement ownership. Hierarchical skeletons fail before expansion after one bounded outline repair; every final SMALL/MEDIUM/LARGE/SINGLE_SHOT plan is checked again by `TaskExecutionBriefCompiler` and converges on the shared one-same-route-repair/one-authorized-escalation boundary before the plan gate. `ExactPlannerRouteAttestation` requires immutable physical-ledger evidence for both strict calls and throws before any further escalation on a mismatch. `validatePlan` adds the broader expanded-body quality checks; those legacy heuristics remain gated behind `validation.v3-strict` (default OFF), but requirement ownership is execution authority and is unconditional.
- **SINGLE_SHOT surface fallback:** explicit CLI, library/module, HTTP/API/server, and static-web
  wording remains authoritative. When the requirement states none of those runtime boundaries,
  deterministic synthesis defaults to `LIBRARY`, not `HTTP`; absence of a boundary is not evidence
  for endpoint scoring or independent HTTP test generation. Backticked HTTP operations retain the
  method/path whitespace for every absolute route, including root-level paths such as
  `GET /health`; normalizing inline-code slash spacing must never collapse that to `GET/health`
  because the exact source-route gate would then reject the synthesized plan before worker spend.
- **Prompts** in `src/main/resources/prompts/*.md` plus active `.txt` prompts loaded by specific non-tool agents. Dead rollback archives (`planner.v*.txt`, legacy `planner.txt`, `triage.txt`, `reviewer-v2.txt`) were removed in the 2026-07-02 prompt-audit cleanup; rollback uses `PromptAuditEntry.previousContent` and dynamically-created backups for live prompt files, not inert classpath archives.

## Public cleanup (2026-10-17)

The unreferenced `ConversationAgent` service and its sole-use
`ApplySuggestionTooLargeException` are removed. No production caller or route referenced that
service. Active post-run Ask remains `chat/ChatService`; `/api/conversation` still uses
`ConversationController` and its shared `conversation-system.md` prompt. The prompt is retained.

## Single-shot positive runtime constraints

`SingleShotSurfaceClassifier` excludes explicitly negated surface/framework clauses before its
keyword checks, while retaining contrast clauses (`but`, `instead`, `however`) and `not only`/
`not just` positive intent. A library that excludes HTTP/CLI remains a library; an API without a
CLI remains HTTP. The same filtering applies to framework/project-type inference. This is bounded
heuristic classification, not a natural-language proof of architecture.

## Anthropic platform workspace scope (2026-10-17)

Optional `ANTHROPIC_WORKSPACE_ID` configures `spring.ai.anthropic.workspace-id`.
`AnthropicWorkspaceHeaders` attaches `anthropic-workspace-id` to normal admitted-attempt and forced
tool-call clients only when the selected key matches the configured platform key. An unrelated
BYOK credential never inherits the platform workspace. Empty configuration preserves old requests.
Local socket tests verify header inclusion, omission for BYOK, and unset-workspace compatibility.

## Bounded DeepSeek decisions across transports (2026-10-17)

`deepSeekExtraBody` retains native worker thinking while disabling it for bounded structured agents
and reviewer task IDs. OpenRouter translates that policy to `reasoning.enabled=false`; Fireworks
uses `reasoning_effort=none`. Provider-routing/usage hints survive. A live verification capability
is checked before a provider call and before each physical dispatch, including transient retries.


## Current provider transport compatibility (2026-10-18)

`OpenAiResponsesAdapter` translates direct GPT-6/6.1 requests into the Responses contract inside
`OpenAiNativeToolClient`; router admission, physical-attempt callbacks, bounded HTTP decoding,
usage, cached tokens and reasoning-token accounting remain shared. Stateless requests use
`store:false`, preserve encrypted output with its originating model, and replay function-call IDs
with tool results. Partial or refused output cannot dispatch tool calls. Gateway and historical
OpenAI models retain Chat Completions, and the existing Chat SSE switch does not apply to Responses.

Anthropic 5.5 models omit deprecated temperature fields. Forced-tool salvage skips models whose
current API rejects forced tool choice and falls through to the existing normal tool transport.

## Provider qualification fixes (2026-10-18)

Explicit customer plan-task counts bound classification (including cache/fallback) and final
compilation. SINGLE_SHOT cannot erase an explicit multi-task decomposition; classifier cache v4
and a 2,048-token JSON ceiling prevent stale verdicts and common truncation. Python bootstrap
preflight requires owned configuration tests plus an authoritative artifact; normal same-route
plan repair applies before approval. Rebind customer/platform artifacts after every ownership
repair so the acceptance contract does not retain rejected task ownership.

For current Claude 5.5 classifier/accuracy metadata attempts only, the existing admitted Anthropic
transport adds low effort and Sonnet `between_tools` or Haiku/Opus `disabled` thinking. Spring AI
1.1.8 lacks the Sonnet enum, so the deadline-bound factory extends its serialized request in a
scoped interceptor. Worker/reviewer generation retains provider-default reasoning.

`AnthropicVisibleResponse` collapses visible text/tool generations after each successful admitted
Anthropic attempt and removes Spring AI thinking/redacted-thinking generations (`signature`/`data`).
This prevents first-result readers from treating a thinking block as the answer, keeps private
reasoning out of worker/UI text, and preserves the original response usage and stop reason.

Outline admission always requires a non-empty executable task array, independently of the optional
validation-v3 graph gate. Empty/missing-task native payloads enter the existing single same-route
schema retry (`planner.outline.schema-repair`); a second empty result fails planning without scope
collapse or entering a coherence patcher that cannot create tasks. Provider/auth/timeouts remain
outside schema retry.

## Provider failure classification (2026-12-10)

`LlmFailurePolicy` owns the shared terminal-control distinction used by router retry and final
chat synthesis. Cancellation, interruption (excluding socket timeout), provider-start fences,
execution authority, BYOK context and projected budget denial are terminal even when wrapped.
Retry uses typed HTTP status (429/5xx), Spring AI transient failures and transport failures;
arbitrary exception text does not authorize another attempt. Existing dispatch admission,
retry limits and route policies still apply. Tests use typed provider faults.

### Gemini continuation and terminalization repair (2026-12-10)

Opaque Gemini function-call signatures now travel on the originating AssistantMessage, with an
exact requested-model key, through GeminiContinuation. A singleton tool-ID cache is no longer an
authority for a later message. Unsigned messages and a different model receive no signature.
Explicit context caching is separate and unchanged. Empty HTTP 200 bodies are handled inside the
post-transport failure recorder, so a prepared attempt receives a failure terminal call without
fabricating usage. The 26-test Gemini continuation/native-client cohort passes; qualification is
synthetic messages and loopback HTTP, not live provider behavior or end-to-end ledger recovery.

### Provider stream repair qualification — 2026-12-10

B16/B17/B18 now pass the 36-test OpenAI-wire client/assembler/transport `verify` cohort.
Incomplete streams cannot expose executable calls: both terminal reason and DONE are required;
missing native finish_reason is also suppressed. Received usage is retained rather than replaced
with zero. The byte reader bounds all bytes before UTF-8 decoding, so comments and framing consume
the same budget and no line/event can grow beyond it. First-token wait races task completion and
failure under the caller ceiling. A real executor task is interrupted and its registered input
body is closed on exit, including late acquisition; tracing context is captured before dispatch.
Synthetic regressions verify immediate 503 preservation, empty completion, and task/body shutdown
before/after a first chunk. Live socket cancellation and provider accounting after disconnect are
not proven. Streaming remains default OFF; no activation, provider spend or migration change.

## Final plan admission
PlannerOutputUtils retains all parsed tasks. PlannerTaskCapPolicy owns the bounded coarsening
retry. AdmittedPlanFactory checks the last candidate again after all repairs for size plus
scope or skeleton ownership. Explicit source routes take precedence over heuristic aliases.


RootBuildContract keeps root tasks aligned with explicit stack requirements.
OrderStatusContract supplies the persisted lifecycle status during aggregate correction.
RunPlanningCoordinator passes the workspace to TaskExecutionBriefCompiler for initial and repaired
candidates. AlembicRevisionInventory rejects colliding numeric revisions and existing file targets.
This checks filenames, not the entire Alembic dependency graph.

### Repository migration allocation

The planning coordinator and coherence passes supply the execution workspace to safety
enrichment and final normalization. Generated numeric Alembic revisions consult that directory
before assignment. Explicit revisions must still pass the final history check. The inventory
checks filenames and occupied numeric prefixes. It cannot infer Alembic graph ancestry.

### Action route reconciliation

When both literals name actions, typed-client and general action matching compare their
canonical parent paths. Path parameters may have different names. Different nested parents
remain distinct. The existing copied collection-route correction and top-level typed noun
aliases are unchanged. This is a narrow check and does not establish payload equivalence.

### Plan revisions

Use package-private PlanRevisionFactory for normalization that replaces tasks, descriptions, touched files or hard constraints. Its toBuilder copies preserve unrelated evidence. Extend PlanRevisionFactoryTest when adding a revision shape.
