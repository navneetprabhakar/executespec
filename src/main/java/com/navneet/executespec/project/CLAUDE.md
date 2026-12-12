# Project source and linking package

## PR lifecycle activity + webhook-onboarding surfacing (2026-08-05)

- **PR_MERGED on the polling path:** `project/pr/PrRefreshService` flips OPEN→MERGED/CLOSED
  directly (it never crosses `applyWebhookUpdate`), so poll-detected merges previously produced a
  notification + cascade but no activity event. The refresh loop now calls
  `PullRequestRecordService.emitPrTransitionActivity(record, merged)` guarded on the actual
  transition (`stateChanged && wasOpen`), mirroring the webhook path's transition guards — a
  re-delivered webhook or repeated refresh cannot append duplicates because emission is bound to
  the state transition, not the state. PR activity payloads now also carry the run linkage
  (`runId`) alongside repo/prNumber/prUrl. Pinned by `PrRefreshServiceMergeActivityTest`.
- **`GET /api/runs/{id}/prs` additive DTO fields:** `PullRequestController.PrSummary` gains
  `ciStatusReason` (stable value `WEBHOOK_NOT_INSTALLED` only when `ciStatus` is UNKNOWN and the
  durable `project_repo.webhook_installed` column PROVES no PR webhook; null otherwise, including
  when install state is unknown) and `repoId` (the ProjectRepo UUID, so the frontend can offer
  `POST /api/repos/{repoId}/webhook`). Install state is resolved through
  `PullRequestRecordService.webhookInstalled(repoId)`, which returns null — never false — for a
  missing repo row. Pinned by `PullRequestControllerCiStatusReasonTest`. The project dashboard's
  separate `PrSummaryDto` (`project/dashboard/ProjectDashboardController`) carries the same
  additive `ciStatusReason`/`repoId` pair through the identical decision rule and the shared
  per-repo `webhookInstalled` resolution, so run-PR and dashboard PR surfaces agree.

## Dashboard recent-run task-proof projection (2026-08-05)

`project/dashboard/ProjectDashboardController` no longer projects the raw persisted run status
into its recent-run rows. It batch-loads the page's agent tasks (`AgentTaskRepository
.findByRunIdIn`) and applies `api/RunMapper.displayRunStatus`, so a persisted COMPLETE run with
durable non-DONE goal evidence displays PARTIAL on the dashboard exactly as it does on the run
list and run detail (the 2026-07-24 task-proof contract). Pinned by
`ProjectDashboardTaskProofStatusTest`.

## Dashboard run counters bucket by display status (2026-08-05)

`project/dashboard/ProjectDashboardController.DashboardDto` gained additive `partialRuns`, and all
four run counters (`activeRuns` / `completedRuns` / `partialRuns` / `failedRuns`) now bucket by the
customer-facing DISPLAY status. Persisted PARTIAL runs were previously invisible in every bucket,
and a persisted-COMPLETE run with non-DONE durable goal proof counted as completed even though the
run list shows it as PARTIAL (`RunMapper.displayRunStatus`, now public). The controller counts
persisted COMPLETE/PARTIAL/FAILED/active statuses via the existing count queries, then moves
COMPLETE runs whose display status is PARTIAL from completed to partial using a run-id-only query
(`PipelineRunRepository.findRunIdsByProjectIdAndStatus`) plus one batched
`AgentTaskRepository.findByRunIdIn` read — each run lands in exactly one bucket. Pinned by
`ProjectDashboardTaskProofStatusTest`.

## CI failure autofix delivery admission (V359)

`project/pr/CiFailureAutoFixService` derives one immutable finding key from the persisted PR id,
GitHub check-run id, and head SHA. Before calling `FindingPatchSubmitter`, it acquires
`ci_failure_delivery_claim` under the existing pessimistic PR-row transaction. The finding key is a
database primary key, so concurrent webhook redeliveries have one admission winner across JVMs.
The initial `pipeline_run` insert receives the same `triggered_by_finding` through
`RunOrchestrator.SubmitPolicy`; there is no post-submit stamping gap. A successful or reused PATCH
run transitions the exact claim token to DISPATCHED and binds its run id in a separate committed
transaction. The CLAIMED row and its PR-attempt reservation commit before asynchronous submission,
so provider work never starts under an uncommitted webhook transaction. A caught submission
failure transitions that token to FAILED and releases the reservation. FAILED claims, plus expired
CLAIMED claims with no discoverable run, may be atomically reclaimed. Expired claims first search
the atomically stamped run marker and bind that run instead of creating a duplicate. Pre-V359
terminal runs are reconciled through their existing marker before any new PATCH submission.

## Project Chat confirmed actions (V292)

`project_chat_confirmation` stores only a token digest and canonical secret-free action scope.
Web/CLI grants are action/provider/model/target, actor, host-org and project bound, short-lived and
consumed once before confirmed architecture, generated-document or code-review work. Both
controller and service require `ProjectAccessGuard.assertCanWrite`; unsafe chat actions without a
confirmed handler stay unbound.

The supported actions are `REGENERATE_ARCHITECTURE`, `GENERATE_PROJECT_DOC`, and
`RUN_CODE_REVIEW`. They are explicit Web/CLI/OpenTUI buttons or commands, not structured proposals
emitted by the chat model. The issue response returns the 256-bit bearer once; clients retain it in
process memory only, while PostgreSQL stores SHA-256 token/target/scope hashes. Scope includes the
initiating actor, host org, project, canonical target, exact provider/model and immutable hard
budget. The grant expires in five minutes by default and is consumed in a committed `REQUIRES_NEW`
transaction under a pessimistic row lock before external work. Expiry, substitution, wrong actor or
tenant, and replay fail closed; executor failure never resurrects authority.

`ProjectChatController.info` returns `confirmedActionModels` resolved under the host org's matrix
overrides. Confirmed execution reuses one V282 action reference and exact route through repository
architecture, combined architecture, generated-doc, and asynchronous Code Review calls. Adaptive
routing and failover are prohibited. The initiating member receives usage attribution while key
resolution stays on the host project credential subject. Exact-route/context failure and the
architecture deterministic-fallback case return 503 rather than false success. Hard caps are:

- architecture: 1,000,000 total tokens, $10, 64 provider calls;
- generated docs: 200,000 total tokens, $3, 2 provider calls;
- code review: 300,000 total tokens, $5, 2 provider calls.

V292 also makes `activity_audit` append-only and serializes hash-chain writers with a transaction
advisory lock. A real V291→V292 migration rehearsal and a real PostgreSQL two-consumer race prove
schema idempotence/mutation rejection and exactly-one consumption respectively.

`ProjectRepo` is the provider-neutral project source registry; `ProjectRepoLink` attaches a source
to one or more projects. The legacy GitHub fields and `/api/repos` contracts remain supported.

## LOCAL sources (V278)

- `POST /api/projects/{projectId}/sources/local` is write-guarded and registers or renews a LOCAL
  connector. It accepts random client-minted UUIDv4 `localFolderId` and `installationId`, a bounded
  label/revision/capability set, small path-free metadata, and a 30-300 second lease.
- The server never accepts or stores an absolute local filesystem path. `source_key` for LOCAL is
  the opaque `localFolderId`; labels and metadata are not used to reconstruct a path.
- Registration is idempotent for `(owner_user_id, local_folder_id, installation_id)`. A different
  installation attempting to claim the same user/folder identity fails with 409.
- Connector state is derived from `source_lease_expires_at`: future means `ONLINE`, expired or
  absent means `OFFLINE`. Registration proves only `LINKED`, not readable/inventoried/ready source.
- LOCAL rows are user-owned. The controller and service both enforce project-write access: only a
  PROJECT_ADMIN/PROJECT_DEVELOPER member or an explicitly controller-validated ORG_ADMIN/
  SUPER_ADMIN may register or heartbeat one. Same-org membership alone is not authority, and a
  cross-org `PROJECT_VIEWER` cannot register one.
- The normal cloud clone pipeline rejects LOCAL rows with 422 — `ProjectRepoService.resolveForRunStrict`
  keeps LOCAL sources out of cloud runs unconditionally. This prevents a null GitHub identity from
  failing deep in clone/push code.

## Heartbeat + local-run binding (2026-07-17 slice)

- `POST /api/projects/{projectId}/sources/local/{localFolderId}/heartbeat` (write-guarded) renews
  the lease for the holding installation only: unknown folder → 404, foreign installation → 409,
  not linked to the project → 404. It never creates sources or links, and only overwrites the
  stored revision when a non-blank one is supplied (registration, by contrast, is a full metadata
  re-declaration and overwrites).
- **Local-run admission** (`ProjectRepoService.resolveForLocalRunStrict`, called from
  `RunController.submit` when `localExecution=true` and a `projectId` is present): every selected
  LOCAL source must be owned by the submitter, registered to the `RunRequest.localInstallationId`
  the client sent, and hold a currently-ONLINE lease — otherwise 422 before quota, billing, or any
  provider spend. SCM sources pass through unchanged (the client works in its own clone). Local
  submits with a projectId also now get the same `ProjectAccessGuard.assertCanWrite` as cloud
  submits (previously skipped entirely).
- The CLI half lives in `executespec-cli` `core/src/localSource.ts`: installation identity at
  `<configDir>/installation.json`, folder identity at `<dir>/.executespec/local-source.json`,
  `ensureLocalSourceRegistered` + `startLocalSourceHeartbeat` (45s cadence vs the 90s default
  lease); `run local` binds only on explicit intent (`--project` flag or the directory's link
  file), degrades to an unbound local run when the endpoint is absent (older backend), and fails
  closed on a 409 foreign-installation conflict.
- `LocalProjectSourceService` has TWO constructors; the production one is explicitly
  `@Autowired` (the package-private Clock overload is test-only). Removing that annotation breaks
  context startup — this was caught live, not by the mocked unit tests.

V278 makes the GitHub identity columns nullable only for LOCAL rows, backfills neutral SCM fields
for existing rows, and adds scoped unique/indexed local identities and lease lookup.

## SCM project sources (V284)

- New remote attaches resolve through `ScmRepositoryClientRegistry`; no project controller or
  service chooses a provider by testing which credential happens to exist. `GITHUB` remains the
  default only for the legacy request/row compatibility path.
- `scm_repository_id` is the immutable provider identity (GitHub numeric id / Bitbucket UUID) and
  is mandatory for every new remote attach. Slugs in `source_key` are display/assertion values and
  may change after a provider rename. V284 enforces owner-scope uniqueness on
  `(owner, scm_provider, scm_repository_id)` while leaving unverified legacy rows nullable.
  Bitbucket reads and syncs use the stored UUID after attach, then refresh the display slug from
  canonical provider metadata.
- Repo-level mutations use ownership authority, not visibility authority: syncing shared source
  metadata and installing a GitHub webhook require ORG_ADMIN for ORG-scoped repos and the owner for
  USER-scoped repos. The service repeats this check before any SCM credential lookup, provider call,
  or persistence even when a controller has already admitted the request.
- Manual GitHub webhook installation returns a secret-free structured admission result rather than
  collapsing server configuration, missing/invalid PAT, repository access, GitHub permission,
  rate-limit, and upstream outage failures into one 502. The response carries eligibility state,
  blocking gate, error code, actionable reason/remediation, retryability, and safe upstream status;
  the `message` alias ensures the shared web transport presents the real reason instead of its
  generic status fallback. The outbound GitHub call is bounded by a 5-second connect deadline and
  20-second request deadline, safely inside the web transport's 30-second request deadline.
- GitHub repository attachment also preserves the typed upstream category. An inaccessible private
  repository, rejected credential, missing repository, rate limit, and provider outage cannot be
  collapsed into a generic 502. The controller returns a secret-free error code, safe message,
  retryability, and exactly one provider-specific access action (`UPDATE_GITHUB_ACCESS` /
  `UPDATE_BITBUCKET_ACCESS`) or `RETRY`; no failed lookup writes a repository or project link.
- Repository topology and HEAD evidence have an explicit cache-invalidation boundary.
  `ProjectSourceFreshnessInvalidator` deletes the exact repo-scoped Workspace Health origin-SHA key
  and the exact linked project staleness keys after sync, after-commit link/unlink/create+link, and
  signed GitHub push/merged-PR observations. It resolves only persisted repo/link rows and never
  scans Redis keyspaces. Redis invalidation is fail-soft so a committed mutation or acknowledged
  signed webhook is not converted into a customer failure; the existing bounded TTL remains the
  outage fallback.
- Provider credentials are resolved server-side as short-lived `ScmCredential` values. DTOs and
  `project_repo` store only credential-free metadata and an HTTPS clone URL with no userinfo,
  query, or fragment.
- Bitbucket Cloud currently supports catalogue, attach, metadata sync, deterministic source
  readiness, and source browsing. It intentionally does **not** advertise cloud/local execution,
  architecture/codemap generation, code/PR review, GitHub webhooks, `.executespec` bootstrap, or
  PR links. Those actions are hidden in Web and rejected at the server capability boundary.
- GitHub and LOCAL behavior remains compatible: legacy GitHub rows derive their old capabilities
  from the registered GitHub adapter; LOCAL rows retain their lease-bound local-hands contract.

## Review admission (V281)

`ProjectRepoService.resolveGitHubReviewRepoStrict` is the canonical admission boundary for the
GitHub-backed PR Review and Code Review surfaces. Both require a `repoId` that is currently linked
to the named project. The caller-supplied `repoFullName` is only a compatibility assertion: a
mismatch is rejected, while the durable `ProjectRepo.githubRepoFullName` is passed downstream.
LOCAL and non-GitHub SCM sources are rejected before quota checks or provider spend.
`ProjectAccessGuard.assertCanWrite` rejects `PROJECT_VIEWER` and unassigned same-org users; writes
require SUPER_ADMIN, host ORG_ADMIN, or explicit PROJECT_ADMIN / PROJECT_DEVELOPER membership.

## Least-privilege project membership (V285)

V285 idempotently backfills missing `PROJECT_ADMIN` memberships for project creators before the
write guard removes the old same-org compatibility grant. Direct member administration validates
the three supported project roles and is host-org-only; cross-org collaborators must use the
expiring, email-bound project invite/accept flow so external-sharing policy and consent cannot be
bypassed with a raw user id.

## Durable semantic code-index readiness (V286)

- `project/rag/CodeIndexingService` no longer treats the presence of any V223 chunk as readiness.
  `CodeIndexWorkspaceIdentity` now owns the canonical
  `projchat-<repoId>-<sha256(projectId,repoId,fullRevision)>` clone identity;
  `CodeIndexWorkspaceMaterializer` publishes that clone through a bounded single flight and an
  atomic temporary-directory move, removes poisoned partial targets, pins full commit revisions,
  and returns structured source failure codes.
  repository-intelligence authority resolution reuses this exact server-derived identity rather
  than accepting or reconstructing an arbitrary filesystem path.
  `project_code_index_state` is authoritative per `(project_id, repo_id)` and binds every result to
  the repository's current source SHA/revision.
- Lifecycle is explicit: `UNINDEXED`, `INDEXING`, `READY`, `PARTIAL`, `STALE`, `FAILED`. READY
  requires a pinned revision, a non-truncated inventory, no deferred/failed files, and 100% of
  eligible files covered. Counts, coverage, truncation and fixed failure reasons are durable and
  exposed through `GET /api/projects/{projectId}/code-index`.
- Index workers acquire a database lease with a monotonically increasing fencing token. Chunk
  replacement/deletion checks the exact unexpired owner/token, so an expired JVM cannot publish
  after a restart takeover. Partial refresh-cap runs are resumable because unchanged files do not
  consume the next pass's refresh allowance.
- Inventory traversal is deterministic, symlink-safe and bounded. Manifest/build/source paths are
  prioritised, deleted/no-longer-indexable files are removed, and an inventory ceiling is reported
  as `PARTIAL` rather than hidden.
- Credential-like paths are rejected through `SensitiveWorkspacePathPolicy` before file reads, and
  high-confidence credential content is rejected through `GeneratedSecretScanner` before chunking
  or embedding. Because excluded paths do not enter the current eligible set, a successful refresh
  also deletes any older chunks for a file that has become sensitive.
- `search_code` remains an embedding-backed chunk similarity aid, not a language-aware relationship
  graph. The response and Repos UI explicitly report `relationshipGraphAvailable=false`; the
  ripgrep-backed `search_repo_files` path stays available for exact/regex lookup whenever semantic
  readiness is absent or partial. FastContext is not referenced by this production path. Code-index
  materializations are isolated by project + repository + the full source revision digest; the
  project-scoped lease can no longer race another project's lease against a shared checkout.
- Project Agent range expansion reuses that exact materialization through
  `memory/chattools/ProjectRepositorySourceReadTools`: `read_repo_file_range` is a pure
  `PROJECT_READ` callback capped at 200 inclusive lines / 24k characters and refuses any source
  path that is unlinked, absolute, traversal-bearing, symlinked, Git metadata, credential-like, or
  over 5 MiB. This is lexical evidence context, not semantic or relationship analysis.
- The explicit refresh endpoint may return HTTP 202 with `status=UNAVAILABLE` when the governed
  embedding route cannot run. Web reads the response status (`QUEUED | UNAVAILABLE | PARTIAL |
  READY`) and fixed reason instead of translating every accepted response into “queued”; current
  readiness status/reason and the RIPGREP fallback remain visible. Refresh is idempotent for
  `READY` and already-`INDEXING` states: it returns the current admission status without scheduling
  redundant provider work.
- The Repos surface keeps code-index loading, loaded-empty and failed states distinct. A failed
  readiness request renders a retryable unknown-state notice and preserves the last known
  projection; it never hides the subsystem or treats an outage as evidence that no semantic index
  exists.
- V290 makes provider policy part of readiness. The current 1536-dimensional schema supports only
  governed OpenAI `text-embedding-3-small`, but embedding is a dedicated capability independent of
  the project's code-generation provider. Anthropic, Gemini, DeepSeek, OpenRouter and Fireworks
  projects can therefore use semantic retrieval when their current key-source and org provider
  allow-list authorize an OpenAI embedding key. OWN_KEYS still cannot fall through to a platform
  key; when no authorized OpenAI capability exists, readiness is honestly lexical-only and an old
  READY state is dynamically exposed as STALE.
- Embedding execution-context idempotency is actor-scoped through an opaque hash in the v2 policy
  epoch. The immutable context records the initiating member for usage attribution, so a different
  authorized project member refreshing the same repository/SHA must receive a separate context
  rather than hitting `IDEMPOTENCY_CONFLICT` before inventory and reporting 0/0 files.
- **2026-08-04 current-source readiness** — code-index readiness resolves the authenticated actor's
  cached SCM default-branch HEAD through `WorkspaceHealthService`; `ProjectRepo.lastSyncedSha` is
  not current-source authority. An unavailable current HEAD yields
  `CURRENT_SOURCE_REVISION_UNAVAILABLE`, disables semantic claims, and retains lexical fallback.
  UNINDEXED UI reports coverage as not measured and renders the actual lexical-fallback and
  relationship-graph capability booleans rather than hardcoded labels.

## System Map UI evidence states

- Current map, history, rules/violations, decisions and repository-contract coverage retain
  separate loading/failure/loaded-empty states. A secondary request failure cannot become “No
  previous versions”, “No rules”, an all-PASS rules list, an empty decision cache or “Link repos”.
- Navigating between projects clears every secondary System Map projection before the next
  project's requests settle. The generation fence still drops late responses, while the eager
  clear prevents the prior project's history/rules/contracts from appearing under the new project
  route.

## Hostile project-document admission (V288)

- `ProjectDocumentService` reads multipart streams through a hard byte ceiling and treats the
  declared MIME and original filename as untrusted display metadata. `DocumentTypeInspector`
  recognizes only strict UTF-8 text, PDF and bounded non-macro OOXML (DOCX/XLSX/PPTX); ordinary
  archives, traversal/duplicate entries, polyglots, binary/legacy Office formats and compression
  bombs are rejected before persistence.
- Every required upload passes the local `DocumentMalwareScanner` contract. Enterprise and the
  default configuration fail closed on scanner unavailable/error; the deterministic baseline pins
  EICAR rejection without a network dependency. It is an integration seam, not a claim that the
  built-in signature check replaces a full enterprise AV engine.
- Tika extraction is hard-bounded and returns typed page/character/token evidence. Per-file and
  transactionally serialized per-project document/byte/page/text/token quotas are enforced before
  the accepted row and blob commit. Extracted text also passes `GeneratedSecretScanner` before the
  blob/row commit; restart processing repeats that check before writing a workspace copy, chunking,
  lexical publication or embedding dispatch. Credential-bearing content fails with the stable
  `CREDENTIAL_CONTENT_DETECTED` code and the matched value is never retained or logged.
- User filenames are NFKC-normalized display labels only. Storage uses
  `docs/.uploads/<document-uuid>.bin`, while `project_document_blob` is authoritative for new
  uploads so a restarted JVM can reconstruct its workspace copy. Internal path, actor and parser
  reason fields are excluded from API JSON; clients receive only a stable `errorCode`.
- `ProjectDocumentIndexJob` is the real async event listener (the old self-invoked `@Async` method
  was synchronous) and scans stale UPLOADED/EXTRACTING/EMBEDDING/RETRY_PENDING rows. A row-locked
  lease carries an owner, monotonic fencing token and expiry. Every phase transition and the atomic
  chunk-replace+READY transaction revalidates the exact live fence; cancellation invalidates it.
  An expired JVM therefore cannot publish after another JVM takes over.

## Governed document/code retrieval (V290)

- `EmbeddingService` no longer owns or reads a global key directly. It resolves the dedicated
  OpenAI embedding capability under the current org key-source/allow-list, creates an
  `EMBEDDING_JOB` V282 context, and asks `LlmExecutionDispatchGuard` for the exact current
  USER/ORG/PLATFORM source.
  PLATFORM is possible only when SYSTEM/HYBRID policy explicitly authorized it; OWN_KEYS cannot
  fall through. Every physical embedding attempt writes a V283 provider/model/key-source/tenant/
  user/project/token/cost/latency success-or-failure row.
- V354 logical-operation admission is rooted in the durable document processing attempt or the
  `(project, repo, source SHA)` code-index identity. `EmbeddingOperationRoot` issues one-shot
  authority, document/code workers heartbeat it with their existing DB lease, and every batch
  carries that authority into `EmbeddingService`. Completion follows the durable chunk/READY or
  code-index completion boundary. Lazy project-chat indexing cannot replay PARTIAL/FAILED provider
  work; only the explicit code-index refresh may begin a new invocation. Interactive retrieval
  queries still have no durable query-attempt row, so ENFORCED mode rejects semantic embedding
  before transport and uses lexical fallback; SHADOW remains observational until a real query root
  exists. Document and code-index source/correlation IDs are compact 128-bit SHA-256 projections of
  their full immutable identities, preserving document/revision/attempt separation within the
  execution-context columns' 96-character limit. `EmbeddingService` enforces the same limit when it
  normalizes any remaining caller-supplied embedding source.
- V290 adds `retrieval_mode`, `embedding_provider`, and `embedding_model` to
  `project_document`; historical READY rows are truthfully backfilled to OpenAI
  `text-embedding-3-small`. `project_document_chunk.embedding` is nullable so lexical-only chunks
  are durable without fabricated zero vectors. Semantic SQL requires `retrieval_mode=SEMANTIC` and
  a non-null vector.
- Unsupported/missing-key document jobs finish as `LEXICAL_READY` and PostgreSQL full-text search
  remains available after restart. A governed semantic-query outage also degrades to the same
  bounded lexical corpus. The document API/Web label `SEMANTIC READY` versus `LEXICAL READY` with a
  fixed readiness reason; it never exposes a historical vector as currently semantic-ready after
  route drift.

## Semantic indexing
Document dispatch carries the same attempt-specific identity as the operation root.
Code chunk publication locks the control row before mutation and rechecks expiry using the
database wall clock. Search binds to a fully covered READY source SHA and fencing token.
The inactive model callback remains disabled.

## Recovery and ownership

[V413](../../../../../resources/db/migration/V413__version_pull_request_projections.sql)
versions pull request projections. CI attempts remain owned by the claim store. Refresh
activity follows commit. A rejected submission requires redelivery while CI auto-fix remains off.

### CI delivery and document indexing

Keep unattended CI fixes disabled by default. V359 delivery claims reconcile prior PATCH
runs before the attempt cap. A new PATCH insertion and its claim binding commit together
through ReservedPipelineRunStore. The token, lease, open PR and observation head must
still match. This does not independently fetch the current remote branch head. Every two minutes a bounded
sweep checks expired reservations, binds a unique existing PATCH run or frees the
attempt for signed redelivery. It never submits a new run. Ambiguous history
requires operator reconciliation. Do not synthesize a new check from a branch name.

Document indexing passes the compact attempt-specific document identity through both
the operation claim and embedding batch. Under enforced admission, the two policy
resolutions must return the same customer authority before the transport is called.
