# `frontend/` — React + Vite dashboard

> Last reviewed: 2026-07-10 (2.0.0).

React 18 + Vite 5 + Tailwind CSS 4 + TypeScript 5.3. **Console (`frontend/src/console/`) is the default and only protected web chrome** since 2026-06-12 (RL-2026-06-027). `App.tsx` mounts `ConsoleShell` for every protected route; the old `localStorage es:console='1'` opt-in path and `ide/IdeWorkspace.tsx` shell are deleted. The `ide/` package remains the route-level implementation layer for runs, projects, billing, org settings, benchmark tracking, etc.; it is no longer a mounted VS Code-style workspace shell. The production **Signal** chrome shell was retired and, as of the **2026-05-23 cleanup**, its dead shell (`Shell.tsx`) + all rebuilt **pages** were deleted. The only `signal/pages/*` left are the standalone **public** pages (auth/login, marketing/pricing, legal, shared) + `MiscPages` (whose `AdminPage` backs the `/admin/*` deep links) — none have protected chrome by design. Shared-link routes live in `SharedPages.tsx` so they do not pull the admin page chunk. The shared `signal/components/` primitives + `signal.css` are reused by protected surfaces and stay. The legacy V2 sidebar + V3 top-bar shells (`components/`, `pages/`, `v3/`) were **deleted** (commit `5f5e4aaa`); only `signal/`, `ide/`, `console/`, `hooks/`, `lib/`, `stores/`, `types/`, `design-system/` remain under `src/`. Single Vite build into the Spring Boot JAR at `src/main/resources/static/`. (The "## Top-level layout" + "## Chrome + routing" sections below carry the full structure + routing model.)

Run-result truth: a null-score `PARTIAL` run renders “Needs review,” and `statusReason=LOCAL_EXECUTION` renders “Changes ready locally — not server-verified.” A failed BUILD run that stops before validation explains that no score was produced; only PATCH/benchmark-shaped runs use the intentionally-unscored explanation. Do not relabel LOCAL-hands completion as verified success until the server ingests and validates a bound diff/test evidence bundle.

Integrations lists the authenticated user's secret-free Personal Access Token metadata and revokes
active tokens through the canonical backend route. The list never returns or renders PAT plaintext.

**IDE workspace overhaul (2026-05-22, `frontend/src/ide/`) — historical, superseded by RL-2026-06-027 as the mounted shell:** this created the VS Code-style `ide/IdeWorkspace` shell and the route-level surfaces that still exist today. The shell itself is now deleted; the surviving `ide/` package is the route-level implementation layer rendered inside `ConsoleShell`: `IdeRunResult`, `IdeCompose`, `IdeLive`, `IdeProject*`, `IdeBilling`, `IdeOrg`, `IdeSystem`, `IdeDiscovery`, `IdeKit`, and companion panels. The **V3 multi-solution execution lane** (`/api/executions`) remains intentionally not surfaced — it is feature-flagged OFF (`TierConfig.executionViewEnabled=false` default; `App.tsx` redirects `/projects/:id/executions/*` away), so V2 is the only active execution path.

## Signal primitives (`signal/components/`)

The reusable surface that every Signal page builds on. **Net-new this round (2026-05-15→16):**

- `Modal.tsx` — `Modal`, `ConfirmModal`, `PromptModal` with focus-trap, ESC dismiss, click-backdrop dismiss. Mobile-friendly (slides up on narrow screens). Replaces every `window.confirm` / `window.prompt` across Signal pages (9 destructive surfaces + 3 prompt surfaces verified).
- `Loaders.tsx` — `Spinner`, `LoadingState`, `SkeletonRow`, `InlineLoader`. Wired on HomePage / ProjectPulsePage / ProjectComposePage so the first paint shows shimmer rows instead of the empty state.
- `Markdown.tsx` — full GFM renderer (`react-markdown` + `remark-gfm`) mapped to the `.signal-md*` classes. Replaced a hand-rolled GFM-subset parser on 2026-05-21 that silently dropped tables / nested lists / task lists / strikethrough (LLM replies rendered garbled). **All chat UI renders every message (both user + assistant) through it** — SpecChat, ProjectChatPage, ResultPage run chat, ProjectArchitecturePage, and the IDE project chat. `.signal-md*` classes are styled in `signal.css` (Signal) and re-mapped to `--ide-*` tokens via `.ide-root .signal-md*` in `ide.css` so markdown looks native in both chromes. Trade: ~+30 KB gzip for correct GFM.
- `CostProgressBar.tsx` — green 0–80 % / amber 80–100 % / red ≥100 % of hard cap, `role='progressbar'`, `aria-valuenow`. Wired on LivePage.
- `SpecChat.tsx` — "Build my spec" trigger + assistant chat with Markdown rendering. The launcher is also exposed on ComposePage / ProjectComposePage.

The shared 4-band score palette + `verifiedScore` thresholds live in `Primitives.tsx` (Button kinds: `primary | secondary | mint | coral | ghost`). `VerdictPill` thresholds align with `RunCard` / `ScoreRing` / HomePage / AllRunsPage: **≥85 = Shippable**, 70–84 = Needs review, <70 = Failed (since 2026-05-16; previously ResultPage used 90).

## Top-level layout

```
frontend/
├── package.json                     # deps + scripts (build / dev / format:check / lint)
├── vite.config.ts                   # Vite config + dev-server proxy /api → :8080
├── tailwind.config.ts               # token-aware Tailwind
├── tsconfig.json                    # strict TS; path alias @/ → src/
├── .eslintrc.cjs · .prettierrc.json · .pa11yci.json · A11Y.md
├── public/                          # manifest.webmanifest · sw.js (PWA) · trust-pack.pdf
└── src/
    ├── main.tsx                     # app entry + theme/chrome reconciliation (no analytics init)
    ├── App.tsx                      # routes — ConsoleShell for every protected route
    ├── index.css · tokens.css       # global + Graphite/Signal palette + 4-band score colours
    ├── ide/                         # route-level surfaces rendered inside ConsoleShell (no longer a mounted chrome)
    │   ├── Crumbs.tsx                # compact breadcrumb trail reused by project/run detail surfaces
    │   ├── IdeSurfaces.tsx           # IdeWelcome / IdeCompose / IdeLive
    │   ├── IdeRunResult.tsx · runResultUtils.ts  # flagship run detail + pure verdict/diff/log helpers; Steps renders goal/continuation state, budget evidence, and model-ranking evidence; Evidence renders runGoalDecision plus verificationLedger
    │   ├── IdeProject(s|Tabs|More|Settings).tsx · projectMoreUtils.ts · projectChatUtils.ts · projectSettingsUtils.ts · projectArchitecturePanels.tsx · projectUi.tsx  # project workbench + pure helpers + shared project widgets
    │   ├── IdePlan.tsx · planUtils.ts  # plan gate + pure status/managed-AI plan helpers
    │   ├── IdeMore.tsx · moreUtils.ts  # Runs/Account/Deployments + pure work/account helpers
    │   ├── IdeOrg.tsx · orgUtils.ts  # api-keys / org-members / org-settings + F3 grid + pure org helpers
    │   ├── IdeSystem.tsx · systemUtils.ts  # notifications/search/more/audit/empty-project + pure system helpers
    │   ├── IdeDiscovery.tsx · discoveryUtils.ts  # insights/library/migrations/templates + pure discovery helpers
    │   ├── IdeBilling.tsx · billingUtils.ts  # billing dashboard + plans / gateway checkout + pure billing helpers
    │   ├── IdeAgent.tsx · agentState.ts · agentPanels.tsx · agentSandboxPhase.ts · agentSession.ts · agentChatStream.ts · agentChatHistory.ts  # web/project/run agent control-plane orchestration, reducer, render panels, sandbox-phase presentation, scoped sessions, chat streaming, and history mapping
    │   ├── IdeKit.tsx                # code viewer + command palette + tokenizer + badges
    │   ├── IdeIcons.tsx              # inline-SVG icon set (activity bar + per-language file icons)
    │   └── ide.css                   # VS Code Dark+/Light+ tokens ([data-theme]) + the --signal-* token bridge
    ├── console/                     # default mission-control shell (ConsoleShell + ConsoleHome + ConsoleDecisions + AnnouncementBanner + announcement.ts + console.css)
    ├── signal/                      # RETIRED chrome (Shell.tsx deleted); only PUBLIC pages + shared components survive
    │   ├── components/              # shared primitives — many reused by ide/ (SpecChat, CostProgressBar, Markdown, Modal, Primitives, Loaders, PrReviewPanel, CodeReviewPanel, PrCommentInbox, GcpCredentialPanel, VerdictPill…). Chrome.tsx (TopBar/SectionHeader/…) is still used by the surviving public pages; the dead Shell.tsx was deleted in the 2026-05-23 cleanup.
    │   ├── pages/                   # standalone PUBLIC pages only (auth/marketing/legal/shared) + MiscPages(AdminPage); all protected surfaces are IDE-native
    │   ├── lib/                     # runUtils (repoDisplayName / repoIdFor / runTitleFor / relTime)
    │   ├── hooks/ · icons/
    │   └── signal.css               # .signal-* component styles (reused by ide/ via the ide.css token bridge)
    ├── stores/                      # Zustand: useAuthStore, useUiStore (theme + uiMode pinned to 'console' via initUiMode), useRunStore, useSseStore
    ├── hooks/                       # useSse, useTierPermissions, useIsMobile, useDocumentTitle
    ├── lib/                         # api/ split client + billing/execution clients + runStatus/ui helpers
    ├── types/                       # project.ts
    └── design-system/              # contrast.{ts,test.ts} (WCAG ratio helpers + dormant vitest test) + primitives.css
```

## Chrome + routing (Console default)

The default chrome is the **Console shell** (`console/ConsoleShell`). `App.tsx` renders every protected route inside `<ConsoleShell/>`; the old `localStorage es:console` opt-in path, `IdeWorkspace`, and `uiMode` switching code are gone (`useUiStore.initUiMode()` now hard-pins `'console'`). The shell is a control plane, not an editor: a top bar (Merge Rail brand mark + "ExecuteSpec" · `PlanGateIndicator` · **Start** CTA · ⌘K palette · theme cycle · notification bell with unread badge · account menu), a slim left nav (**Start** /compose · **Work** /runs · **Projects** · **Team** /org-members · **Setup** /setup, plus live "Recent work" + "Projects" disclosure lists and an **Operator** section — Admin + Benchmarks — for SUPER_ADMIN), and a mobile drawer + bottom tab bar mirroring the same five nav items (RL-2026-06-045 restored the brand mark + section icons across the top bar, drawer brand row, and sidebar headings). The Merge Rail mark loads from `public/assets/brand/merge-rail/executespec-merge-rail-mark-light.svg`. `/setup` is the umbrella that the nav treats as active for billing/plans/account/integrations/keys/org-settings/insights/audit/deployments/admin/benchmark. The routing model:

- **Public routes** (`/login`, `/register`, `/verify`, `/forgot-password`, `/reset-password`, `/accept-invite`, `/auth/callback`, `/welcome`, `/pricing`, `/trust`, `/terms`, `/privacy`, `/dpa`, `/shared/:token`) render **standalone Signal pages** with no chrome — there is no IDE-native auth/marketing surface yet.
- **Protected routes** mount inside `<ConsoleShell>` and render route-level surfaces: `/home`→ConsoleHome, `/decisions`→ConsoleDecisions, `/compose`→IdeCompose, `/plan/:id`→IdePlan, `/live/:id`→IdeLive, `/result/:id`→IdeRunResult, `/runs`→IdeRuns, `/projects`→IdeProjects, `/projects/:id/*`→IdeProjectTabs/IdeProjectMore, `/projects/:id/setup`→project setup index for Members/Repos/System map/Activity/Settings, `/account`→IdeAccount, `/billing`→IdeBilling, `/plans`→IdePlans, `/api-keys` + `/provider-keys`→IdeApiKeys, `/org-members`→IdeOrgMembers, `/org/settings`→IdeOrgSettings, `/integrations`→IdeIntegrations, `/admin`→IdeAdmin, `/deployments`→IdeDeployments, plus the discovery/system surfaces (`ide/IdeDiscovery.tsx` + `ide/IdeSystem.tsx`). `IdeCompose` owns the run setup form, including provider/model selection, cost cap, TDD/Figma options, and the per-run "Confirm model upgrades" toggle that sends `requireConfirmationBeforeExpensiveContinuation`.
- Operator routes are double-gated: `ConsoleShell` only links Admin/Benchmarks for `SUPER_ADMIN`, and `App.tsx` wraps `/admin`, `/admin/*`, and `/benchmark` in `SuperAdminOnly` so a direct URL redirects non-superadmins to `/home` before the operator shell renders.
- Admin user/org tier, role, and status select writes must open `ConfirmModal` before calling admin APIs in both admin implementations (`signal/pages/MiscPages.tsx` and `ide/IdeSettings.tsx`). Keep confirmation copy in `signal/pages/adminSafety.ts`, pin dangerous cases such as SUPER_ADMIN role changes and suspension in `adminSafety.test.ts`, pin both-source wiring with `frontend/scripts/assert-admin-write-guards.mjs`, and keep non-destructive UI proof in `adminWriteConfirmationUi.test.tsx` that select changes do not call write APIs until the modal confirm action runs.
- Protected route page titles use semantic `h1.ide-h1` headings. The chat-first `/agent` route uses a visually hidden `h1` via `.ide-sr-only` because its visible hero is conditional; do not regress to `div.ide-h1` page titles when adding new protected surfaces.

- Project chat canonicalization: `/projects/:projectId/agent` is the single project-scoped agent-session surface. The historical `/projects/:projectId/chat` URL is compatibility-only and redirects to the agent route; new navigation must not point at the legacy `IdeProjectChat` shell.
- Agent run tracking keeps the current session composer mutation-gated, but it must not disable the top-bar **New conversation** action. A linked run can remain active or wait at its plan gate while the operator starts an independent conversation; project switch/unlink/create remains disabled until that execution is terminal.
- **The only Signal page reachable from the protected tree** is `MiscPages`' `AdminPage` at `/admin/*` (deep links with no IDE surface). Bare no-id `/live` + `/result` redirect to `/runs`. The **2026-05-23 cleanup** deleted the 22 orphaned `signal/pages` files (run-loop + `projects/` + `account/`, incl. billing/plans) plus the dead `signal/components/Shell.tsx`, once the Signal-removal waves had ported them IDE-native (`ide/IdeBilling.tsx`, `ide/IdeOrg.tsx`, `ide/IdeSystem.tsx`, `ide/IdeDiscovery.tsx`). The **2026-06-20 public-page cleanup** reduced `ExtraPages.tsx`, `LegalPages.tsx`, and `MiscPages.tsx` to only their routed public/admin exports, then split shared-link routes into `SharedPages.tsx`. Surviving `signal/pages/`: `AuthPages` · `AuthCallbackPage` · `AuthRecoveryPages` (forgot/reset password) · `ExtraPages` (accept-invite/pricing/trust) · `LegalPages` (terms/privacy/DPA) · `SharedPages` (shared report/project links) · `MiscPages` (Admin).
- `LegacyRedirect` collapses old prefixes (`/v3/*`, `/v4/*`, `/signal/*`, `/p/*`, `/dashboard`, `/org/*`, `/exec`, `/team`, …) to canonical paths.

All surfaces share `useAuthStore`, `useUiStore` (theme), and `useRunStore`. The legacy V2 sidebar (`AppLayout`) + V3 top-bar (`Shell`) chromes were deleted in `5f5e4aaa`.

`SecurityConfig` whitelists `/api/shared/**` + `/api/invites/preview` for public read paths (V175 cross-org sharing + share-link surfaces).

## Tokens + theming

Single source of truth: [`executespec-docs/backend/design/ui-tokens.md`](../../executespec-docs/backend/design/ui-tokens.md). Palette is **Graphite + Signal**:

- Graphite base (`--c-graphite-*`) for surfaces + chrome.
- Signal Blue (`#5B8DEF`) for primary actions + brand accents.
- 4-band score palette — green (pass) / blue (info) / amber (partial / needs attention) / red (failed).
- `[data-theme='light']` overrides for the light theme. `useUiStore.setTheme(t)` applies pre-paint via `<html data-theme>` + persists to localStorage.

WCAG-AA enforced for body text + form controls. `frontend/src/design-system/contrast.{ts,test.ts}` ships pure-function ratio helpers + a vitest-shape regression test pinning every (token, surface) ratio + 3 counter-examples that must still fail. Dormant until vitest is wired into CI.

JetBrainsMono variable font is the single typeface for the entire app (PR #108, 2026-05-11 unification).

## API client

`frontend/src/lib/api/` is the primary API client. `transport.ts` owns `BASE`, auth headers, `ApiError`, error parsing, token refresh, and the shared `req<T>` / `reqText` helpers; `core.ts` preserves the stable import surface while owning shared cross-domain DTO/type contracts. The server-owned terminal-run projection lives in `runOutcomeTypes.ts`, and the goal-doneness decision DTO (`GoalDonenessDecisionData`, incl. `independentProofGapOnly`) lives in `goalEvidenceTypes.ts`, so adding outcome/goal parity does not grow the ratcheted shared DTO registry (`core.ts` re-exports both). Domain modules (`runs.ts`, `projects.ts`, `auth.ts`, `org.ts`, `billing.ts`, etc.) export endpoint helpers through `index.ts`; billing plans and managed-AI/payment APIs are co-located in `billing.ts` (the removed standalone `billing-api.ts` must not be reintroduced), and notification DTOs/preferences live in `notifications.ts`. Project settings updates, including target-branch and branch-naming fields, must use `projects.ts:updateProjectSettings` rather than a component-level `fetch`; GDPR archive downloads use `misc.ts:downloadUserDataExport`. `agent.ts` owns agent-session REST helpers and re-exports `agentStream.ts`, which owns the POST-SSE stream parser/dispatcher. ArchUnit test `arch/ApiContractTest` asserts frontend API URLs resolve to registered backend `@*Mapping`s.

Protected-route session hydration is an explicit state machine. `useAuthStore.loadMe` owns the
single in-flight `/auth/me` attempt, preserves authentication truth on transient failures, and
records a retryable hydration error; `ProtectedRoute` renders that error instead of leaving
`isAuthenticated=true, user=null` behind a permanent spinner. The raw automatic refresh request in
`transport.ts` must keep the shared 30-second deadline even though it cannot call `req()` without
recursing.

For the full audit of which endpoint is consumed by which frontend file, see [`executespec-docs/backend/architecture/frontend-api-usage.md`](../../executespec-docs/backend/architecture/frontend-api-usage.md). The agent POST-SSE client treats `done`/`error` as explicit terminal events and rejects a transport EOF/read failure after a partial stream, so a dropped connection cannot be rendered as a completed answer; once `done` is parsed, a later proxy reset cannot overwrite that authoritative completion with a network error, while a terminal server `error` still wins. `IdeAgent` treats the subsequent session/gate refresh as best-effort synchronization rather than turn execution, so refresh failure cannot reclassify a completed turn. JSON transport keeps a 30-second default but accepts an explicit `timeoutMs`; synchronous architecture generation uses 5 minutes, per-repository architecture regeneration and project-document generation use 3 minutes. Add long-operation deadlines at the endpoint wrapper, never by weakening the shared default globally.

## Build + lint gates

```bash
npm install
npm run build               # production build
npm run dev                 # Vite dev server (proxies /api → :8080)
npm run format              # prettier --write
npm run format:check        # prettier --check (CI gate)
npm run lint                # eslint (CI gate)
npm run lint:fix            # eslint --fix
```

CI runs `format:check` + `lint` on every PR (`.github/workflows/lint.yml`).

Documented deviations from Google TypeScript style in [`executespec-docs/backend/design/code-style.md`](../../executespec-docs/backend/design/code-style.md): default exports OK for `*.tsx` (D-T1), `any` is warn-mode (D-T2), interface vs type both accepted (D-T3), JSDoc on internal types skipped (D-T4).

## Notable components

> The component names below describe live IDE-native surfaces. The Signal-era page components (`RunDetailTabs`, `ResultPage`, `ProjectDashboardPage`, `PulseTab`, `ProjectChatPanel`, `InlineRunDetail`, `SignalBreakdown`, and the per-panel `*Panel` files) were **deleted in the 2026-05-23 cleanup**; their behaviour was folded into the surfaces named here.

### Agent control plane (`ide/IdeAgent.tsx` + `ide/agentState.ts` + `ide/agentPanels.tsx` + `ide/agentSession.ts`)

- `/agent`, `/projects/:projectId/agent`, and `/runs/:runId/agent` share one protected control-plane surface rendered inside `ConsoleShell`.
- `agentState.ts` owns the pure reducer, local transcript/timeline/action types, stream-event state transitions, title fallback, action extraction, honest bar status (`deriveBarStatus`), run-card helpers (`runPhaseLabel` / `runProgress` / `runOpenPath` / `isTerminalRunStatus`), and display formatting helpers. Keep state changes covered in `agentState.test.ts` before adding more rendering or side-effect logic to `IdeAgent.tsx`.
- `agentPanels.tsx` owns the render-only chat-first panels: `AgentTopBar` (Conversations button · scope chip · honest status · New conversation · a `SettingsPopover` holding chat routing / managed-AI balance / capabilities), `AgentChatsDrawer` (auto-titled, time-stamped conversation history), `AgentProjectContext` (current project, recent/search results, switch/unlink/create recovery), and `AgentConversation` (agent-as-hero markdown messages, cursor-paged history, friendly activity chips, inline gate cards, the pinned `RunCard`, action cards, and composer).
- `agentSandboxPhase.ts` owns the backend run-status → sandbox-phase mapping and the corresponding phase CSS state. Keep this presentation policy out of `agentPanels.tsx`; project context, conversation-history controls, and managed-AI balance now live in focused components.
- `agentToolActivity.tsx` owns the **tool-call grammar**: it pairs each `tool` stream frame with the `result` frame that follows it and renders one inline-sized pill per call — status glyph, friendly label, mono basename file chip, arguments/result behind a disclosure, and a collapsed group above four calls. Status is never invented: a call with no matching result is _dispatched_, and a result is `err` only on an explicit failure marker. Do NOT reintroduce a flat chip list in `agentPanels.tsx`, and do not add a chevron to the summary — `.ide-root details > summary::before` is the app's one disclosure marker.
- `AgentApprovalCards.tsx` owns `GateCard` (in-transcript) and `GateQueueRow` (drawer) plus `gateCostLabel` / `gateQueueMeta` / `gateAge` / `relTime`. Both share one anatomy so an approval is the same object wherever the operator meets it. **Approval state is a 3px leading stripe (`is-pending` / `is-approved` / `is-rejected`), never a body repaint**, attention is the calm in-place `agent-await` pulse (reduced-motion aware), and the controls stay ghost — `Reject` is `ide-btn danger`, which reddens on hover only. The run card follows the same stripe rule.
- **Streaming caret.** `MessageBubble` renders `.agent-caret` for the live `pending:assistant` edge only. It blinks on its own 1.1s `step-end` clock, decoupled from token arrival, so a stall does not read as a freeze; it is a sibling of the markdown tree so a react-markdown remount cannot restart it. Reduced motion settles it to steady rather than hiding it.
- These extractions took `agentPanels.tsx` from 1,684 to ~1,560 lines; `GodClassLineCeilingTest` was lowered to match (the ratchet only moves down).
- **Chat-first redesign + live run card (RL-2026-06-196):** `/agent` is a single centered conversation, not a 3-rail layout. The top bar shows an **honest status** ("Waiting for you" amber when an action/gate is pending or the active run is `AWAITING_APPROVAL`; "Running" while it executes); the internals live behind the ⚙ settings popover. After the agent submits or the user approves a run, `IdeAgent` polls `getRun` + `getLiveCost` (4s) and pins a **`RunCard`** in the chat (phase · current task · progress · live cost vs estimate · Open · Stop) that owns the active run across every phase and is de-duped out of the inline gate list. Cost/consequence ("N tasks · ~N credits · opens a PR", "nothing bills until approval") render on the action/gate cards. Also: dropped the internal `[Run id]` transcript prefix, stick-to-bottom scroll, dismissible errors (`error:clear`), Escape-closes-overlays, and Chats-drawer rows with scope badge + relative time. Supersedes the RL-195 right-rail layout.
- **Remote sandbox operator plan + frontend/backend slices (2026-06-29):** the Web Agent UX direction is documented at [`../WEB_AGENT_REMOTE_SANDBOX_OPERATOR_PLAN.md`](../../executespec-docs/backend/plans/source-repository/WEB_AGENT_REMOTE_SANDBOX_OPERATOR_PLAN.md). Keep the existing Console shell and chat-first architecture, but reframe `/agent` as the remote sandbox operator. Slice 1 updates `agentPanels.tsx`/`ide.css`/`IdeAgent.test.tsx`: the empty state is now a remote-sandbox launcher, top-bar CTA says "New sandbox", settings expose "Sandbox creation" instead of Run API jargon, `create_cloud_run` renders as a typed sandbox proposal card, local-only requests stay as CLI handoff cards, plan gates render as inline sandbox approval cards, and the active run card becomes a remote-sandbox cockpit with phase chips, task/evidence/route KPIs, and evidence-first terminal actions. Slice 2 turns the Chats drawer into an operator queue with a first-class "Awaiting approval" group and summary counts, `IdeAgent` hydrates the pinned sandbox run from durable `AgentTurnResponse.linkedRunId` after reload, and the drawer consumes additive `AgentSessionResponse.latestLinkedRun*` backend fields so cross-session rows can show the latest sandbox title/status without loading every transcript. Slice 3 remediates the PDF audit findings: historical chat is collapsed into a compact Recent answer disclosure only for settled assistant history, so a newly submitted or pending user prompt remains visible; launcher/proposal/composer surfaces show the pre-run sandbox contract and trust boundary; gate cards and the approval inbox expose project, route, age, risk, task count, credits, estimate, cap, and approve/reject actions; settings lead with Sandbox policy and hide raw provider/capability diagnostics in a disclosure; Managed AI copy replaces the old ES AI credit label and shows "Managed credits not configured" instead of a zero/zero balance when applicable; mobile `/agent` shows a labeled Sandbox CTA plus pending-approval pill; and project/run agent routes now select only matching scoped sessions, never a stale all-project session. `ConsoleShell` now suppresses the global announcement banner on active work routes (`/agent`, `/plan`, `/live`, `/result`) and adds command-palette entries for new sandbox, waiting approvals, and latest sandbox. Do not move CLI/VS Code local-hands file/shell permissions into WEB. Current gate DTOs do not expose requester/owner, so approval queue UI must not invent one.
- **Web search + uploads + declutter (RL-2026-06-195):** the composer has a file picker + drag-drop that POSTs to `/api/agent/sessions/{id}/attachments` (`lib/api/agent.ts` `uploadAgentAttachment`) and passes `attachmentIds` on the next turn; the global `ConsoleShell` sidebar collapses (localStorage-persisted, desktop-only; mobile drawer unchanged). `agentState.ts` holds `attachments`. (The condensed right rail + sessions rail from this pass were replaced by the RL-196 chat-first surface above.)
- `agentSession.ts` owns exact WEB session scope matching and standard create-session request construction. Project-scoped chat must match `projectId` with no `runId`; run-scoped chat must match the exact `runId`.
- `agentChatStream.ts` owns project/run chat reply assembly over `streamAgentTurn`: standard WEB capabilities, token accumulation, proposal link text, no-token fallback, and stream-error propagation. Route components still own slash commands and optimistic chat state.
- `agentChatHistory.ts` owns project/run conversion from durable `AgentTurnResponse` rows into visible chat history. Keep timestamp sorting and transcript-field filtering there instead of duplicating adapters in route files.
- `IdeAgent.tsx` owns route params, data loading, stream side effects, action confirmation handlers, and refresh sequencing. Browser/Web routes can confirm cloud-run proposals and plan gates; local shell/git/working-tree actions remain CLI/VS Code-owned.
- **Conversation/project truth contract (2026-07-29):** an agent session is durable conversation history, not a restorable filesystem workspace. The drawer must say that explicitly, loads at most 100 sessions with a visible ceiling notice, closes through `POST /api/agent/sessions/{id}/close`, and pages turns backward using the authoritative `GET .../turns/page?limit=100&before=<oldestTurnId>` cursor metadata (the legacy turns array is older-server compatibility only). `/agent` loads and searches real projects, shows the current project name, and creates a new scoped conversation when switching or unlinking; those context mutations are disabled for every nonterminal linked execution, including `AWAITING_APPROVAL`, and the unsent draft travels in router state to the new scoped conversation. New-project recovery must use the canonical `/projects` create form through `agentProjectHandoff.ts`, preserving source session, draft, conversation provider/model, and return path, then return to `/projects/:id/agent` to create the new project-scoped session. Chat provider/model controls persist through `PUT .../sessions/{id}/route`, carry into intentional new/project-scoped conversations, and apply only to conversation replies; Web Agent run confirmation sends no implicit route pin, so org-matrix/per-task routing applies.
- **Agent chat UX fixes (2026-08-05, founder pre-demo pass):** (1) the empty-state hero is a
  compact `OperatorIntro` — one honest line + suggestion chips + a collapsed "How it works"
  disclosure that retains the full stage/contract/trust copy unweakened. (2) Assistant markdown
  actually renders: the CSS selector was `.agent-msg.agent` while the component emits
  `agent-msg assistant`, so replies fell back to the plain `pre-wrap` bubble (raw-looking blob with
  doubled line gaps); assistant/system bodies now use `white-space: normal` with scoped
  `.signal-md-h*` sizes, user bubbles keep `pre-wrap`. (3) Conversation titles are derived
  deterministically (`agentState.deriveSessionTitle`): non-generic server title → first user
  message → `latestLinkedRunTitle` → "Empty conversation" (`createdAt === updatedAt`, no linked
  run) → project name + start time; lazy send-time creation also persists the first ~60 chars of
  the first message as the server title (`conversationTitleFromMessage`). (4) Closing a
  conversation is optimistic: the row disappears immediately, the archive request runs in the
  background, and failure restores the row with a visible error. (5) Sessions are created LAZILY —
  switching project scope or consuming a project handoff is navigation + draft/route transfer
  only; `ensureSession` creates (or reuses an empty same-scope session) on the first message.
  (6) `AgentProjectContext` is a compact labelled dropdown (`#agent-project-select`) + Unlink +
  Create project instead of the overflowing project tab strip. Pinned by `agentState.test.ts` and
  `IdeAgent.test.tsx`.
- WEB `create_cloud_run` confirmation loads the proposal project's linked repositories through
  `getProjectRepos`, starts with no repositories selected, and sends the exact selected repo UUIDs
  as `selectedRepoIds`. A linked project cannot be confirmed until at least one remote-executable
  repository is explicitly selected; loading failure and browse-only repository sets fail closed.
  A project with no linked repositories sends an explicit empty list rather than omitting the
  boundary. `AgentRepositoryScope.tsx` owns the typed repository-choice contract, fail-closed
  confirmation predicate, and selection UI; keep this authority out of the proposal card and
  stream lifecycle code.
- Web agent chat usage is displayed as included conversation usage, not pending AI credits. `IdeAgent.tsx` prepends the current visible token totals and billing boundary to the streamed conversation so cost questions can answer from session facts; run credits remain separate and charge only through the plan-gate approval path.
- Agent runtime copy must describe only evidence the product can prove: actions/evidence are retained
  subject to retention policy, BYOK cost caps are optional, and a PR is prepared only after
  publication gates pass. Do not claim that every event is permanently audited, every run is
  capped, or every terminal run necessarily opens a PR.
- **Sandbox correctness contracts (Phase 4, 2026-07-19).** `agentActionPolicy.ts` is the single confirmability predicate (`isConfirmableCloudRun` / `isCloudRunAction` / `cloudRunBlockingReasons` / `cloudRunBlockingCopy` / `requiresProjectSelection`) consumed by BOTH `agentPanels.tsx` rendering and `IdeAgent.tsx` confirmation dispatch — do not reintroduce a bare `action.type === 'create_cloud_run'` check in either place. It honours the backend `AgentTypedAction.actionContext` (`AgentActionContext`) as authoritative, and independently requires a non-blank `arguments.projectId`, so a legacy turn replayed without a context cannot become confirmable by omission. A blocked proposal renders `AgentBlockedActionCard.tsx` instead of a confirm card. `agentSessionActions.ts` is the canonical session-creation action: every entry point (`ConsoleShell` header CTA, `Agent: New remote sandbox` palette command, `IdeAgent` header/empty state) mints one `NewAgentSessionRequest` whose client UUID is sent as `CreateAgentSessionRequest.id`, which the backend treats idempotently — navigation alone is never creation. `ConsoleShell`'s "latest sandbox" command reads `latestLinkedRun*` from `listAgentSessions`, never the global `runs[0]`. `lib/specHandoff.ts` replaces the raw `signal:pending-spec` string with a versioned envelope (`schemaVersion`, `handoffId`, `spec`, `projectId`, `repoId`, `scope`, `source`, `createdAt`) that migrates the legacy bare-string form on read. Covered by `agentActionPolicy.test.ts`, `agentSessionActions.test.ts`, and `specHandoff.test.ts`.
- `agentArtifacts.ts` extracts generated fenced-code artifacts from assistant messages. `agentPanels.tsx` renders the artifact rail with file identity, copy, download, preview for browser-safe types, a "Draft sandbox request" composer prefill (renamed from "Use in sandbox", which claimed a runtime that does not exist), and a `/cli-login` local-handoff link; keep artifact parsing covered by `agentArtifacts.test.ts` and rendered affordances covered by `IdeAgent.test.tsx`.
- `lib/api/validationReportTypes.ts` owns the typed final-goal evidence-reference shape shared by
  the run-result API surface and Evidence UI. Keep ledger identity/status/provenance fields there
  rather than duplicating a partial display-only type in `core.ts` or route components.
- Agent and Console shell controls intentionally use at least 32px hit targets for the top-bar buttons, announcement dismiss button, shell brand/CTA/sidebar controls, recent work rows, approval pill, settings icon, artifact actions, artifact handoff link, empty-state chips, attach control, send/stop button, gate-card title, Console home section links, Compose disclosure summaries, project filter chips, account theme/accordion controls, integration action buttons, search input, project chat memory toggle, and project member invite actions. `ConsoleShell` must keep a focus-visible `Skip to main content` link targeting `main#main-content` so keyboard users can bypass the global chrome. `ConsoleShell.test.tsx` pins that the skip link is first in document focus order, activates focus on `main#main-content`, and route changes focus the main content region. Keep visible focus treatment on `.agent-chat-page` controls and the file-attach label; do not shrink these back into text-only chips. `/compose` provider, approval, and cost-cap controls must keep explicit accessible names; project compose provider/mode, project settings fields, org invite/member-role controls, project member invite controls, and search must also keep explicit names. `/org/settings` external-collaborator switch must stay at least 44×32 even though it is styled inline, and model-matrix selects must keep explicit `<tier> <provider> model override` accessible names. `frontend/scripts/assert-agent-a11y-css.mjs` pins the target/focus CSS across `ide.css` + `console.css`, semantic protected-route headings, the `/agent` hidden heading/composer label, the Compose/project/org/search labels, the Console skip link, `/org/settings` control labels, model-matrix select label, and switch size outside `src/` so production `tsc` does not compile Node-only test helpers.
- Browser runtime smoke lives at `scripts/web-agent-browser-smoke.mjs` in the repo root. It logs in with local credentials, serves the frontend on the backend-approved local Vite origins, opens `/agent`, verifies WEB-only capabilities, and sends `commit all files and push to git`; the expected result is `LOCAL_TOOL_ACTION`, a local-hands handoff card, and `Run API` blocked.

### Run detail (`ide/IdeRunResult.tsx`)

- The flagship run-detail surface — tabbed (Overview / Files / Logs / Timeline / PR / Chat), with live cost polling (5s while non-terminal), file auto-refresh, and a verdict-led header. A non-terminal run redirects to its correct surface: `AWAITING_APPROVAL` → `/plan/:id`, actively running → `/live/:id`; `/result` is terminal-only.
- Timeline chart coordinates come from `runResultUtils.timelineTiming`. Missing, malformed,
  non-positive, or completion-before-start timestamps are unchartable and must be omitted; never let
  `new Date(null)` fabricate an epoch-started multi-million-minute task.
- `runResultUtils.ts` owns pure verdict, severity, evidence, line-diff, duration/currency, tab-label, event-log formatting helpers, and run-Ask routing classification (`shouldUseRunEvidenceChat`). Keep new run-result formatting behavior there with `runResultUtils.test.ts` instead of growing `IdeRunResult.tsx`.
- Publication trust facts do not infer execution from terminal status. The status-derived row is
  labeled "Tasks terminal", shows terminal and clean-completion counts separately, and renders any
  FAILED/BLOCKED population as bad rather than green. Physical execution claims require separate
  worker/route evidence.
- Run-scoped Ask defaults to the read-only run copilot (`POST /api/runs/{id}/chat`) for evidence/status/cost/test/file questions; only explicit mutation/new-work prompts use the broader web agent session so evidence questions do not become fresh `create_cloud_run` proposals.
- Failed terminal runs explain weak evidence states in-place: Overview distinguishes validation-reported generated files from the Code tab's visible workspace files, Tests disables re-run when there is no test plan/report, and Cost explains zero-token/zero-credit failures as pre-provider/tool setup stops.
- Run artifact actions are evidence-gated. Push, workspace revert, preview, deploy, and Code ZIP require a terminal run, executor evidence (a started/completed task or final report), and git-derived `ADDED`/`MODIFIED` product files. Bootstrap `.gitignore` / `.gitattributes` files and a clean cloned repository are not generated output or part of the Code count. Report PDF and Share require an actual validation report. Pre-execution failures such as `PLANNER_UNAVAILABLE` therefore expose none of these actions as enabled.
- The Activity Log column must use `logLabel` user-facing categories (`Run`, `Task`, `Approval`, `Plan`, `Usage`, `Tool result`, `Review`, etc.) rather than raw SSE enum names. `logMessage` should summarize typed payloads for approval gates, task waves, token usage, tool results, build/test/reviewer outcomes, continuation decisions, and terminal completion; pin additions in `runResultUtils.test.ts`.
- Model/provider continuation evidence must be explained as a user-facing route choice, not raw policy. `runResultUtils.ts` owns `modelRankingLabel`, `modelRankingDetails`, `modelRankingCandidateLabel`, and `modelRankingCandidateMetrics`; avoid phrases like "unbenchmarked auto-run" or compact internal labels like "no bench" outside operator/debug-only surfaces.
- Non-terminal `REVIEWING` / `VALIDATING` / report-assembly states render a "Current diagnosis" card on Overview instead of leaving a vague badge. `runPhaseDiagnosis` summarizes completed/blocked steps, report readiness, build/test/reviewer facts, and the latest retained log line when available, and points users to Steps or Activity Log without inventing root cause.
- Goal-proof decisions render as proof language, not raw executor enums. Use `goalStateLabel`, `goalDecisionLabel`, and `goalDecisionHelp` for task/run/report goal evidence so `STOP_FAILED` becomes "Proof failed" with explanatory copy, not a product-wide failure claim.
- `ScoreCard` + `ScoreRing` — verifiedScore visualization (4-band colour). Backed by the additive scorer (`scoring.additive-v2`). The header leads with a plain-English verdict sentence built only from the _measured_ signals (build / tests / reviewer) plus an explicit "not measured" list, so the headline can't read "Failed 50%" on a run with a passing build + clean reviewer.
- `VerdictPill` — Shippable / Needs review / Blocked derived from build + tests + reviewer + verifiedScore. Numerics demoted to disclosure.
- `CostProgressBar` — live spend vs budget (green 0-80% / amber 80-100% / red ≥100%, aria-progressbar attributes); on `IdeLive` it shows both spend-vs-hard-cap and spend-vs-estimate.
- `PrCommentInbox` (shared `signal/components/`) — the PR tab's inbound review-comment inbox with Dismiss + apply-as-fix.
- `PrCiWebhook.tsx` (`PrCiWebhookNotice` + `RunPrCiPanel`) + pure `prCiUtils.ts` — PR CI rollup badges plus webhook onboarding: an UNKNOWN CI status with server reason `WEBHOOK_NOT_INSTALLED` renders "CI status unavailable — repository webhook not installed" and a one-click `POST /api/repos/{repoId}/webhook` install action with pending/success/error feedback and a PR-data refresh on success. Mounted on the run PR tab (`RunPrCiPanel` over `getRunPrs`) and the project Pulse open-PR cards; absent `ciStatusReason`/`repoId` (older servers) renders unchanged. Run goal-proof evidence with `independentProofGapOnly=true` renders in neutral `info` styling with evidence-disclosure copy (`independentProofGapNotice` / `goalEvidenceKind` / `goalEvidenceLabel` in `runResultUtils.ts`); a failed run whose credits were durably refunded shows "N credits — refunded" via `creditsReservedDisplay`, and the Evidence tab's Model row prefers the proven `modelsUsed` set with an explicit "Mixed routes" label for `routeAttribution=MIXED` (`reportModelDisplay`).
- Header actions include fork / archive / unarchive / soft-delete, a `⬇ Code ZIP` download (`downloadRunCode` → `GET /api/runs/{id}/download?format=repo`), Report PDF, and Share. "Try another provider" uses `forkRun` with only an `aiProvider` override so the backend preserves the persisted repository selection and clears an incompatible cross-provider model pin.
- Push and permanent Deploy remain disabled until the read-only publication-eligibility endpoint
  returns `eligible=true`; an absent or failed eligibility check fails closed in the UI. Preview,
  code download, and manual test rerun remain available for a PARTIAL run that produced workspace
  changes because those actions do not publish customer code.

### Screens tab (`ide/IdeRunScreens.tsx`)

- Static UI preview on the run result: renders the run's screens as offline HTML produced by the backend `previewrender/` agent. **Distinct from the container preview** (`LocalPreviewStatus` / `startPreview`) — nothing is built or deployed, so it works on runs whose build is red.
- The bundle is model-authored and untrusted. It is fetched as text through `getPreviewRenderSurfaceHtml` (the bearer auth header cannot ride on an iframe `src`) and mounted via `srcDoc` on `sandbox="allow-scripts"` **without** `allow-same-origin`, which is what puts it on an opaque origin. Adding `allow-same-origin` alongside `allow-scripts` would defeat the sandbox entirely — do not.
- `manifest.fidelityNote` is rendered unconditionally above the stage and must stay visible: web renders are close, React Native is structural, and native Android/iOS are interpreted approximations. This output never contributes to `verifiedScore`; do not present it as evidence.
- Mobile targets render inside `.ide-screens-frame.is-device` phone chrome so a 390px render is not mistaken for a narrow web page. Below 900px the surface switcher becomes a horizontal strip.
- Polls the manifest every 3s only while `QUEUED`/`RENDERING`, then stops.

### Plan gate (`ide/IdePlan.tsx` + `ide/planUtils.ts`)

- `IdePlan.tsx` owns the plan approval route: polling the run, redirecting executing/terminal work to the live/result surfaces, approving, cancelling, requesting plan changes, and loading managed-AI balance.
- `planUtils.ts` owns pure plan-route decisions: USD labels, executing/terminal status classification, non-awaiting status copy, managed-AI routing badge severity, managed-AI plan-card copy, and `planFingerprint`. Keep new plan-gate display logic there with `planUtils.test.ts`.
- **RequirementIR approval evidence.** While a run is `AWAITING_APPROVAL`, `IdePlan` loads `GET /api/runs/{id}/requirement-gate` and renders `RequirementGateCard.tsx` for non-LEGACY bindings. ENFORCED mode is fail-closed in the browser: a load error, mismatched `runId`, mismatched exact-plan fingerprint, or `approvalReady=false` disables approval and exposes a retry instead of assuming the requirement contract is safe. A plan-byte change while the route remains at the gate refetches the evidence. READY evidence shows the exact bound digest, requirement / acceptance-criterion / task-binding counts, the requirement-to-task mapping, and each acceptance criterion's expected result + evidence type; BLOCKED evidence shows the server's issue codes and clarification needs. SHADOW evidence is diagnostic only and must never add approval friction. Keep this projection read-only: approval authority remains server-side, and a future client-supplied digest acknowledgement must be a new frozen decision-evidence contract rather than silently changing the current request shape. Pinned by `IdePlan.test.tsx`.
- **Breaking-change acknowledgement (RR-819).** A plan that touches a registered contract with declared downstream consumers cannot be approved without a typed acknowledgement — the server answers **409** until it arrives. `IdePlan` fetches `GET /api/runs/{id}/plan-contract-gate` (**204 = no gate**, which is the overwhelming majority of runs and carries no extra friction whatsoever), and when `requiresTypedAck` is true renders `PlanContractGateCard.tsx`: contract name, type, the detected path the plan touches, the repositories that declared themselves consumers, and the plan steps responsible. This is deliberate friction, so it must keep showing WHAT breaks — a typed acknowledgement that does not say what is being acknowledged is theatre. Approve stays disabled until the exact literal `BREAKING` is typed (trim-only; case-sensitive on the client, which is stricter than the server's case-insensitive compare), then sends `breakingChangeAck` plus the `breakingChangeReportDigest` of the report **that was actually fetched and displayed**. `planContractGate.ts` holds the pure rules: `toGateView` applies the same RR-1459 identity discipline as the plan itself (a report for run A can never gate — or un-gate — run B, and a report with no digest is refused because an unbindable acknowledgement is not one), and `classifyApprovalConflict` separates the two breaking-change 409s. Order matters there: both server messages contain "breaking-change report", so missing-ack is matched first on "type BREAKING" and only then stale on "report you acknowledged"; neither phrase collides with the RR-1459 plan-fingerprint 409. A stale-report 409 clears the typed text and refetches the report, so the user re-acknowledges the change they will actually ship. Pinned by `planContractGate.test.ts` + `IdePlan.test.tsx`.
- **Approval identity is keyed by `runId` (RR-1459).** The router reuses `IdePlan` across `/plan/:runId`, and gate state used to survive a param change — so run A's plan, credits and feedback draft could still be on screen under run B's route, and the server-side `creditsConfirmed` check is a price check that passes whenever the two estimates match. Three things now hold: (1) all gate state resets **during render** (not in an effect) when `runId` changes, so no frame paints A under B; (2) a detail whose `runId` does not equal the route param is treated as absent, so a late fetch or a store write cannot make it approvable; (3) approve sends `planFingerprint` — `planUtils.planFingerprint`, lowercase-hex SHA-256 over the plan JSON, matching `RunController.planFingerprintOf` — and the server answers **409** on a mismatch. An omitted fingerprint (no plan, or no WebCrypto in an insecure context) is "not supplied", never "matched", so the surface degrades to the old behaviour rather than fabricating an identity. Every gate mutation is additionally refused while another is in flight. Pinned by `IdePlan.test.tsx`; do not reintroduce a `run` read that is not identity-checked against `runId`.

### Work/account/deployments (`ide/IdeMore.tsx` + `ide/moreUtils.ts`)

- `IdeMore.tsx` owns the work list, account page, and deployments list/actions. Direct data-export/DSAR/erasure downloads and deployment rollback/delete effects stay in the route component.
- `moreUtils.ts` owns pure work/account helpers: work-list live-status detection, score/cost lookup, bucket counts, search, filter tabs, result/live route selection, score colors, account display labels, permission limit rows, account management link rows, and notification-preference labels. Keep new work-list/account projections there with `moreUtils.test.ts`.

### Project workbench (`ide/IdeProjects.tsx` + `ide/IdeProject.tsx` + `ide/IdeProjectTabs.tsx` + `ide/IdeProjectMore.tsx` + `ide/IdeProjectSettings.tsx`)

- `IdeProjects` — health cards over the project list; `IdeProject` — the project composer with repo scoping.
- Enterprise Project Start Work reuses the global Compose `ModelPicker` and
  `buildIdeComposeRunRequest` exact-route contract. The selected `modelName` is a per-run override,
  resets when the provider changes, and never mutates the project or organization model matrix.
- `lib/runMutationAttempt.ts` owns browser caller-attempt identity for run create/fork/iterate.
  Active Web call sites must execute those mutations through `executeRunMutation` and pass the
  resulting required `Idempotency-Key` to `lib/api/runs.ts`. Pending keys live in `sessionStorage`
  (tab-scoped) and survive an ambiguous network/5xx/in-flight response plus same-tab reload; clear
  them on success or definitive rejection so an intentional repeat creates new work. Storage holds
  only a SHA-256 digest of canonical request bytes plus key/timestamp metadata—never spec/request
  text—and removes the known scoped v1 body-bearing row during upgrade. Hashing is asynchronous;
  callers must await `executeRunMutation`. Keep canonical equivalence, material-change separation,
  secret absence, and retry classification pinned by `runMutationAttempt.test.ts`.
- Project sub-tabs (Pulse / Repos / Runs / Code / Chat / Architecture / Setup / Members / Activity / Settings) live across `IdeProjectTabs` + `IdeProjectMore` + `IdeProjectSettings`. `IdeProjectPulse` shows a last-run hero + `ScoreRing` + signal chips + workspace-health rollup and live-polls runs while any is non-terminal.
- Dashboard run buckets (2026-08-05): `ProjectDashboardDTO` carries additive `partialRuns` (display-status counters — a persisted-COMPLETE run with unproven goal evidence is server-side bucketed as partial). `IdeProjectPulse` renders `Runs · completed / partial / failed` Metric tiles — an older server omitting `partialRuns` renders `—`, never a false 0 — and the run totals in `IdeProjectTabs`/`IdeProjects` include the partial bucket. Pinned by `IdeProjectPulse.test.tsx`.
- `IdeProjectSettings.tsx` owns `/projects/:id/settings`: settings form, reference-doc upload/delete/polling, project memory compaction, and project archive/delete confirmations. Keep settings-specific route effects there; keep pure projections in `projectSettingsUtils.ts`.
- `projectMoreUtils.ts` owns pure helpers for project-more routes: assistant artifact detection, generated-doc freshness stamps, tech-debt category sorting, mobile file filtering, architecture markdown section parsing, invariant/contract rollups, and member display/availability helpers. Keep additional project-more formatting/parser helpers there with `projectMoreUtils.test.ts`.
- `projectArchitecturePanels.tsx` owns the system-map markdown panel (`ArchDocView`): small docs render expanded, large/section-heavy docs lazy-collapse sections, and collapse/expand behavior is covered by `projectArchitecturePanels.test.tsx`. Keep system-map rendering state there instead of growing `IdeProjectMore.tsx`.
- `projectUi.tsx` owns shared render widgets for project sub-surfaces: project-local tabs, inline error/success banners, small metric labels, settings field wrappers, and project-chat message cards. Keep route state/API effects in `IdeProjectMore.tsx`; keep reusable widget behavior covered by `projectUi.test.tsx`.
- `projectChatUtils.ts` owns pure project-chat slash-command planning and display formatting: `/help`, `/team`/`/invite`, `/clear`, `/compile`, `/compact`, `/memory`, `/projects`, `/runs`, `/status`, `/provider`, project-list output, and run-list output. Route components still own navigation, API calls, and optimistic chat state.
- `ProjectChatConfirmationCard.tsx` + `projectChatConfirmation.ts` own the V292 explicit-action confirmation flow shared by the project workbench. The UI asks `GET /api/projects/{projectId}/chat/info` for `confirmedActionModels`, so architecture, generated-doc, and Code Review actions display their own org-override-aware model rather than reusing the chat model. It shows exact action/target/provider/model/expiry and the server-issued hard cap; the plaintext bearer stays only in component memory, is discarded after consume/cancel/error/expiry, and is never written to local/session storage, URL, telemetry, or chat history.
- Supported confirmed actions are `REGENERATE_ARCHITECTURE` (1,000,000 tokens/$10/64 calls), `GENERATE_PROJECT_DOC` (200,000/$3/2), and `RUN_CODE_REVIEW` (300,000/$5/2). Issue/consume uses `/api/projects/{projectId}/chat/confirmations[/{id}/consume]`; a 503 is shown as exact-route failure rather than silently retrying another provider/model. These are explicit project buttons, not model-generated proposals. Current UX limitations remain deliberate and visible: Web architecture uses the default branch, Web generated docs expose EXPLANATION only on this surface, and Web Code Review selects the first eligible linked GitHub repository.
- `projectSettingsUtils.ts` owns pure settings/document decisions: project settings form defaults, edit-permission checks, active document-indexing detection, and document label/status/size display. Route components still own fetches, uploads, deletes, polling timers, and danger-zone actions.
- Tech-debt rollup (category × severity matrix) with a per-category "Fix" → autofix Phase 2 dispatch.
- `CodeReviewPanel` (shared) — Code Review scan results; severity chips → autofix Phase 4 dispatch.
- `PrReviewPanel` (shared) — PR Review verdict popover with "Autofix N comments" → autofix Phase 1, opened from a project PR row.
- Workspace health — per-repo SHA drift + webhook + open-PR count; `IdeProjectRepos` splits fast **Sync** (metadata-only) from explicit **Regenerate** (codemap + per-repo arch rebuild).
- Architecture viewer — Compare History consumes both authorized version bodies from the diff API
  and renders their primary line-level LCS content diff; GitHub `compareCommits` source-file changes
  are secondary correlation, not a substitute for document differences.
- Generated docs — Generate / Regenerate / View / Download for EXPLANATION + SETUP docs.
- Repository Attach-by-URL keeps the panel open on failure and renders the server's safe typed
  `message`. A GitHub credential that cannot see a private repository must tell the user to grant
  that stored credential access or reconnect GitHub; it must not appear as a generic server outage.

### Org settings (`ide/IdeOrg.tsx` + `ide/orgUtils.ts`)

- `IdeOrg.tsx` owns the protected org surfaces: provider keys, org members/invites, org profile/seats/SSO, external-sharing toggle, member suspend/reinstate, audit preview, compliance links, managed-AI policy display, and the F3 model matrix.
- OpenRouter is org-scoped, not a personal-key form. `/provider-keys` fetches `getMyOrg()` to show its
  connected/not-set status and links administrators to the anchored org provider-key section;
  non-admins receive the same discoverable status with a read-only navigation label.
- `orgUtils.ts` owns pure formatting/projection helpers for those routes: BYOK key placeholders, USD display, org-domain parsing, member labels/initials/ids, seat labels, personal Team/Enterprise workspace setup-state labels, provider-key row projection, SAML config-only detection, and model-matrix row/model-label projection. Keep new org-route display logic there with `orgUtils.test.ts`.
- Buyer-demo guardrail: user/provider key forms must honor `permissions.canManageAiKeys`; FREE/PRO/PRO+ org settings should render BYOK/SSO as read-only status, not enabled enterprise-looking controls. Personal BYOK/TEAM/ENTERPRISE orgs should say setup is pending instead of presenting a one-seat personal workspace as a finished team org.
- Accessibility guardrail: org profile, seat, SSO, external-sharing, personal provider-key, and org provider-key controls must keep explicit accessible names even when rendered read-only or disabled for lower tiers.

### Web agent conversations (`ide/IdeAgent.tsx`)

- The session-list loader must not close over the currently selected session. Creation selects the
  returned session id directly; a subsequent list refresh may fall back only when that id is absent.
  Adding `state.selectedId` to the loader callback dependencies creates a selection/reload cycle that
  can overwrite a newly created conversation with the previously selected one.

### Billing (`ide/IdeBilling.tsx` + `ide/billingUtils.ts`)

- `IdeBilling.tsx` owns the protected billing dashboard and plans route: analytics billing/usage reads, managed-AI balance/events, payment-history best-effort fetch, gateway checkout redirects, FREE BYOK upsell, and invoice/payment-method display.
- `billingUtils.ts` owns pure billing display and plan-normalization helpers: dashboard money formatting, managed-AI routing badge severity, run-cap usage summary, invoice row projection, fallback plan ladder, DB plan-row grouping, USD-over-INR preference, yearly discount computation, plan feature copy, and plan price display. Keep new plan/economics display logic there with `billingUtils.test.ts`.
- `GET /api/auth/me/permissions` exposes `quotaModel`, `includedAiCredits`, `unlimitedAiCredits`, and `quotaDescription` so frontend surfaces do not infer quota from the legacy `monthlyRunLimit` integer alone. Managed-key tiers with `quotaModel=MANAGED_AI_CREDITS` render the cap as "AI credits"; BYOK/TEAM/ENTERPRISE keep the unlimited display when the backend reports own-key/unlimited quota.

### System surfaces (`ide/IdeSystem.tsx` + `ide/systemUtils.ts`)

- `IdeSystem.tsx` owns the protected notifications inbox, search page, audit log, empty-project onboarding page, and setup/more menu.
- `systemUtils.ts` owns pure system-surface helpers: notification filtering/read-state/deep-linking,
  outcome-type severity colours, search hit construction, audit filtering/error copy/export CSV
  shaping, active-project filtering, and setup-menu row projection. `IdeAccount` handles the
  `/settings?section=notifications` focus jump once per navigation so preference refreshes do not
  steal focus from a toggle. Keep new notification/search/audit/setup display logic covered by
  `systemUtils.test.ts` / `IdeMore.test.tsx`.

### Discovery surfaces (`ide/IdeDiscovery.tsx` + `ide/discoveryUtils.ts`)

- `IdeDiscovery.tsx` owns the protected insights, library, library-detail, migrations, migration-detail, dry-run/apply modals, and spec-template routes.
- `discoveryUtils.ts` owns pure discovery helpers: tag/credit labels, active-project filtering, library category ordering, insights/provider/outcome/top-user projections, library variant/solution labels, migration file/cost/applicability labels, and template preview/project labels. Keep new discovery formatting/projection behavior there with `discoveryUtils.test.ts`.

### Shared primitives

The reusable surface lives in `signal/components/` and is enumerated in the **"Signal primitives"** section above (`Modal`/`ConfirmModal`/`PromptModal`, `Loaders`, `Markdown`, `CostProgressBar`, `SpecChat`, plus `Primitives.tsx` for `Button` + `VerdictPill`). They are reused by the IDE-native surfaces via the `ide.css` `--signal-*` → `--ide-*` token bridge.

### Theme

- `public/theme-bootstrap.js` — CSP-compatible pre-paint theme bootstrap; `useUiStore.ts` reconciles the
  same `<html data-theme>` state through `setTheme(t)` / `toggleTheme()` and localStorage persistence.

## SSE event handling

`useSse(runId, token)` hook (`hooks/useSse.ts`) subscribes to `/api/runs/{id}/events?token=<jwt>` (scoped JWT, 5-min TTL, `scope=sse` claim) with exponential-backoff reconnect (full refetch on reconnect to catch missed events). Every event is added to a generic in-memory log buffer (`addEntry`) that `IdeLive` renders; specific types additionally drive the store:

- `RUN_DETAIL` — backend pushes the full run-detail JSON in `payload`; parsed straight into `activeRun` (not added to the log buffer). Malformed payload falls back to a refetch.
- `RUN_STATUS` — `payload` carries the status string → `patchRunStatus`; terminal/transition states (`COMPLETE` / `FAILED` / `CANCELLED` / `COMPILING` / `WORKING` / `QUEUED_BATCH` / `IN_PROGRESS_BATCH`) trigger a fallback `fetchRun`. `WORKING` also refreshes the usage badge (credits charged at that transition).
- `GATE_OPENED` — plan tasks are saved → refetch so the plan gate displays.
- `RUN_RESTARTED` / `BUDGET_EXCEEDED` — refetch.
- `BATCH_PROGRESS` / `BATCH_COMPLETE` / `BATCH_FAILED` — refetch.
- `FILE_WRITTEN` — fired by `WriteFileTool` / `EditFileTool`; bumps a file-written tick the file-tree subscribes to (debounced re-fetch of the listing only, no run-metadata refetch).

(The live log + cost telemetry rendering itself lives on `IdeLive` in `ide/IdeSurfaces.tsx`, which also polls `/cost`; the global amber plan-gate chip is `ide/PlanGateIndicator.tsx`.)

## Run-status vocabulary (single source)

`src/lib/runStatus.ts` is the **only** run-status classifier. It is seeded from the backend's own
literal sets — `integration/RunLifecycleService.NON_TERMINAL_STATUSES` for in-flight work and
`integration/RunPipelineSupport.isTerminal` for settled work — and is consumed by `ide/planUtils.ts`
(`isPlanExecutingStatus` / `isPlanTerminalStatus`), `ide/moreUtils.ts` (`isLiveStatus`),
`ide/agentState.ts` (`isTerminalRunStatus`), and `ide/IdeProject.tsx` (the project "Active" count).
Do not add another hardcoded status array: four independent lists all omitted the live
`APPROVAL_RESUMING` state, so an approved run neither routed to Live (RR-1463) nor counted as active
work on its project (RR-1521). `LEGACY_*` arrays hold spellings the current backend no longer writes
but persisted rows still carry; keep new statuses out of them. `runStatus.test.ts` is table-driven
over the backend literal sets and asserts every consumer agrees.

`lib/utils.ts` is down to `errMsg` + `fmtCost`; the other six exports had no importers (RR-1535).
`fmtCost` accepts `number | null | undefined` and returns `—` for unknown input — it must never
render an unknown cost as `$0.0000` (RR-1538).

Browser OpenTelemetry (`lib/telemetry.ts` and the six `@opentelemetry/*` dependencies) was **deleted**
(RR-1534): it registered no instrumentations, created no spans, and its `VITE_OTEL_ENDPOINT` gate was
set in no environment, while still shipping in the first-paint vendor chunk. Backend tracing is
unaffected. Re-introducing browser tracing must start from a real per-environment OTLP endpoint plus
an actual instrumentation registration, not a provider that only calls `register()`.

### All decisions skip (`console/ConsoleDecisions.tsx` + `console/decisionSkips.ts`)

Each row in the `/decisions` queue carries a **Skip** control that hides it from THIS queue in THIS
browser (versioned localStorage, bounded 200 entries, 30-day prune, quota-safe). It is triage
visibility only: nothing is cancelled, rejected, archived, or sent to the server, and there is no
server-side "decision skipped" fact — the four server decisions (SKIP / RETRY / FIX /
ATTEMPT_ANYWAY) belong to the Execution-View per-solution gate, a different surface with its own
state machine. So the copy must keep saying "hidden from your queue … the run is unchanged", the
hidden count must stay visible with a Show hidden / Restore path, and this control must never be
wired to a run mutation without a real backend decision contract behind it. The row is a `div` with
a transparent navigation button plus the skip button — a button inside a button is invalid and
keyboard-unreachable. Pinned by `ConsoleDecisions.test.tsx` (hide, restore, no extra run API call,
reload persistence).

## Truth-surface contracts

Surfaces that report absence must distinguish "none" from "we could not tell you":

- **Per-call LLM ledger** — `/api/runs/{id}/cost` restricts `stepCalls` to own-org ORG_ADMIN /
  SUPER_ADMIN and returns `[]` plus `stepCallsIncluded: false` to everyone else, and pages it
  newest-first via `stepCallsTotal` / `stepCallsHasMore`. Read it through
  `ide/runCostLedger.ts:stepCallsView`, which separates `restricted` / `empty` / `rows` /
  `unavailable`; rendering a withheld ledger as "no per-call attribution is available for this run"
  is a false claim about the run (RR-1552/RR-1558).
- **Contract drift** — `DriftCheckResult.hasDrift` is deliberately false for BOTH `NO_DRIFT` and
  `UNAVAILABLE`, so branch on `status` and use `projectMoreUtils.ts:summarizeDriftResults` /
  `driftSummaryMessage`. Counting `hasDrift` alone presents an unperformable check as clean
  (RR-1631/RR-1658).
- **Console shell rails** — `ConsoleShell` tracks `runsFailed` / `projectsFailed` / `unreadFailed`
  separately. A failed read renders a retry affordance, never "No work yet" or the empty-projects
  "New project" CTA (RR-1655).

## Accessibility

- `frontend/.pa11yci.json` — pa11y-ci config for public surfaces (login, register, plans, pricing, terms, privacy, dpa).
- Dormant WCAG ratio regression test at `src/design-system/contrast.test.ts`.
- See `frontend/A11Y.md` for the enablement guide.

## Design grammar (tokens in `ide/ide.css`, 2026-08-05)

The protected app has ONE visual vocabulary. Reach for a token; do not add a literal.

- **Type.** `--ide-font-ui` is the UI face. `--ide-font-mono` is **opt-in** — code, identifiers, and
  columns of aligned numbers only (`.ide-mono`, `code`, `pre`, `kbd`). `.con-root` used to force
  JetBrains Mono onto every word of UI prose; it no longer does, and re-adding a blanket monospace
  `font-family` to a shell class regresses the whole app. Ramp: page title 24 / card title + body 14 /
  labels + buttons 13 / captions + badges 12. **Nothing below 12px**, and hierarchy comes from weight
  and token tier, never opacity.
- **Shape.** `--ide-r-control` (6px) for controls and pills, `--ide-r-card` (10px) for containers,
  `--ide-r-pill` (999px) for badges and dots. Three roles, no fourth.
- **Space.** `--ide-s1…--ide-s6` = 4/8/12/16/24/32.
- **Controls.** Every button, input, and select is `--ide-control-h` (32px) or `--ide-control-h-lg`
  (38px). `.ide-btn` is the accent-filled commit action, `.ide-btn.ghost` is everything else,
  `.ide-btn.danger` is a ghost that turns destructive on hover only, and `:disabled` is unmistakably
  dead. A control must fit its label or let the row wrap — never `overflow: hidden` on a control.
- **Containers.** One visible edge per box. A card inside a card takes a tint (`.ide-card .ide-card`,
  `.ide-inner`); an inline callout is `.ide-note[.ok|.warn|.bad|.info]` — a tint plus a 3px leading
  edge, not a second full stroke.
- **Selection** is a fill plus strengthened text, never a border or an inset ring. Status/identity is
  a quiet pill or an edge bar and must not fight the hover/selection grammar.
- **Alignment.** A leading status badge in a list is a fixed-width COLUMN (`.ide-work-row > .ide-badge:first-child`,
  and the 84px grid track in the run Evidence ledger). Letting the badge label size itself pushes every
  row's title to a different x — the defect this pass was opened for.
- **Disclosures.** All `<details>` inside `.ide-root` share one chevron + control-height summary.
- **Motion.** `--ide-ease` only; hover changes colour, not position.

Before/after evidence for the pass lives outside the repo in `ux-gallery/` (92 pairs, desktop
1600×900 + mobile 375×667, captured on the provider-free `web-qa` fixture stack).

## Recent work (kept as breadcrumbs)

- **Run-result recovery-card + mobile layout QA pass (2026-08-05, provider-free web-qa walk)** — founder-reported: the terminal "NEXT STEP" card on `/result/:id` collapsed at desktop widths because `.ide-recovery-card`'s two-column grid sized its second track to the action row's max-content, so a long `terminalOutcome.primaryAction` label crushed title/description into a ~120px sliver with stacked chips and dead space. `ide.css` now lays the card out as a single column (header → copy → chip row → bottom action row, `.ide-recovery-actions` left-aligned with `margin-top`); the same classes serve the "Current diagnosis" card. Same pass: the run Ask composer got `.ide-ask-composer`/`.ide-ask-composer-actions` classes and stacks full-width on ≤600px instead of squeezing the textarea beside the Send/follow-up column; `.ide-code-toolbar` scrolls horizontally in place instead of clipping Revert hunk/Wrap/Copy on phones; and the org-settings workspace-setup callout row uses `alignItems: 'flex-start'` so the "Finish setup" button no longer stretches to the description height. Verified via the web-qa fixture stack with Playwright screenshots at 1600×900, 2000×1000, and 375×667.

- **Top announcement banner (2026-06-18, RL-2026-06-051)** — dismissible `console/AnnouncementBanner.tsx` driven by the `console/announcement.ts` config constant, mounted at the very top of `ConsoleShell` (above `.con-topbar`). Full-width, theme-aware (`.con-root`-scoped CSS so the legacy `.signal-app button` reset can't strip the X), `role="status"`, X dismiss persisted in localStorage keyed by the announcement `id` (a new id re-shows it). "UI component only" — the public feature-flag endpoint exposes booleans only, so the message lives in the config constant; publish/admin wiring (a `SystemAnnouncement` entity + SUPER_ADMIN UI, or a public string-config endpoint) is a later pass. Browser-verified live: desktop + 375px mobile + dismiss + reload-persistence, zero console errors.
- **Run code download affordance restored (2026-06-16)** — the backend `GET /api/runs/{id}/download?format=repo` archive API already existed, but the redesigned IDE surfaces no longer exposed it. `lib/api/projects.ts` now has `downloadRunCode(runId, 'repo'|'zip')` for authenticated binary downloads, `ide/IdeRunResult.tsx` shows `⬇ Code ZIP` beside Report PDF / Share, and `ide/IdeProjectTabs.tsx` exposes `Download code` in the project Work split-pane. Default format is `repo`, which returns the clean repository zip instead of the raw workspace archive.
- **Operator `/benchmark` dashboard (2026-06-09, `benchmark` branch, RL-2026-06)** — the visual surface for the in-app benchmark **tracking** layer (V236 backend). Page `ide/IdeBenchmark.tsx` at route `/benchmark` (+ `/benchmarks` redirect), SUPER_ADMIN-gated via `selectIsSuperAdmin`, with a Console nav link under System after RL-2026-06-027. Read-only API module `lib/api/benchmark.ts` (`listBenchmarks` / `getBenchmark` → `/api/v2/test/benchmark`). Live grid (suite chip · model · resolved% bar · cost · status badge · submission chip) → click a row → detail (KV grid + per-task table with ✓/✗ + `esRunId`→`/runs/:id` links + newest-first event log + leaderboard link). **Polls** (list 5s / selected detail 3s, both skipped when the tab is hidden) instead of SSE — browser `EventSource` can't send the bearer the `/api/v2/test/**` SSE endpoint requires, and polling is real-time enough for benchmark cadence. Verified live against the local backend (2 seeded runs) at desktop + 375px, zero console errors; tsc + eslint + prettier green. See the [benchmark closed-loop plan](https://github.com/navneetprabhakar/executespec-docs/blob/main/backend/plans/benchmark-closed-loop-2026-06-09.md).
- **Filled `.ide-btn` rendered as borderless text — Signal-reset bleed (2026-05-30, `fix/audit-remediation-2026-05-29`, Playwright-verified)** — founder-reported on the `▷ Run spec` CTA ("at the bottom of the screen and doesn't have border"). It was _every_ filled `.ide-btn` in the IDE, not just that one: the IDE renders inside the `.signal-app` wrapper, so the legacy `.signal-app button { background: transparent; color: inherit }` reset (specificity **0,1,1**) outspecified `.ide-btn` (**0,1,0**) and stripped the fill+color → buttons showed as `#ccc` plain text. Fix in `ide/ide.css`: scope the base rule to **`.ide-root .ide-btn`** (0,2,0) so it beats the Signal reset; `.ghost`/`:hover`/`:disabled` variants are already ≥(0,2,0) and untouched. Diagnosed + verified live with **Playwright** (isolated headless browser → login → `/compose` → computed-style + matched-rule enumeration, then before/after screenshots at **1280px + 390px**) — a code-only read had wrongly concluded "filled-but-under-emphasized." Also grounded the CTA in a scoped `.ide-run-action` footer (top divider + enlarged button + full-width on mobile, `IdeSurfaces.tsx`). prettier + build + eslint(0 errors) green. (Playwright harness lives in `/tmp/pw` for future self-verification.)
- **4 founder-reported UI bugs fixed (2026-05-29, post-audit, `feature/ide-ui-bugs`)** — diagnosed in a now-removed audit note; all fixes are frontend-only. **(#1 no Approve on `/result`)** + **(#3 two views per run)**: `ide/IdeRunResult.tsx` now redirects a non-terminal run to its correct surface as soon as its status loads — `AWAITING_APPROVAL` → `/plan/:id` (IdePlan owns the approve/cancel/revise gate), actively-running statuses → `/live/:id` (IdeLive's SSE console, which already auto-returns to `/result` on terminal). `/result` is now terminal-only (PAUSED stays, since it carries the resume action). **(#4 live log dumped raw JSON)**: `IdeRunResult` Logs tab now filters `RUN_DETAIL` events (`isNoisyLogEvent`, mirroring `hooks/useSse.ts`) + `logMessage` caps any single line at 280 chars, so the replay renderer no longer prints the whole run-detail object as one giant row. **(#2 no notification bell)**: added a `BellIcon` to `ide/IdeIcons.tsx` + a `/notifications` bell with a live unread-count badge to **`ide/IdeWorkspace.tsx`** (activity bar + mobile top bar) **and** `console/ConsoleShell.tsx` (top bar); the count polls `getUnreadCount` on the same 12s/nav cadence as the run list (skipped when the tab is hidden). The inbox (`IdeSystem.IdeNotifications`) already existed — it just had no chrome entry point. `tsc` + `eslint` + `prettier` green.
- **Control-plane reframe — quick wins + plan-gate indicator + Console shell (2026-05-27, RL-2026-05-052)** — first slices of the web → control-plane reframe (`docs/plans/web-control-plane-reframe.md`), built on `feat/benchmark-codegen-harness`. (1) **Recent runs now live**: `ide/IdeWorkspace.tsx` fetched the run list once on mount and never refreshed (user feedback #10) — now polls every 12s (skipped when the tab is hidden) + refreshes on navigation, so a just-submitted run / status change appears in the side menu immediately. (2) **Live telemetry on `IdeLive`** (`ide/IdeSurfaces.tsx`): the `/cost` poll already returned `inputTokens`/`outputTokens` but only `costUsd` was used — now surfaces **live token counts** (header chip + a Tokens KV row; falls back to the persisted run totals at terminal so the final total survives — feedback #1) + a **spend-vs-estimate** `CostProgressBar` (against `RunDetail.costEstimateHigh`) alongside the existing spend-vs-hard-cap bar (feedback #2). (3) **Global plan-gate indicator** (`ide/PlanGateIndicator.tsx`): a persistent amber "N awaiting approval" chip in the always-visible status bar + mobile bar — the reframe's highest-leverage piece, since a run paused at `AWAITING_APPROVAL` was easy to miss (it gates the SPEC_SUBMITTED → PLAN_APPROVED funnel step). Reuses `getRuns({status:'AWAITING_APPROVAL'})` (zero backend change), polls 15s (skipped when the tab is hidden), click → popover of waiting runs → `/plan/:id`. Carries straight into the new Console top bar later. (4) **Project pulse live-tracking** (`ide/IdeProjectTabs.tsx` `IdeProjectPulse`, feedback #9): fetched runs once on mount → live project runs never updated; now polls recent runs every 12s while any is non-terminal (skipped when the tab is hidden; stops once all terminal). (5) **New `console/ConsoleShell` + `console.css`** — the control-plane chrome (top bar: brand · plan-gate indicator · New-run CTA · ⌘K · theme · account; slim left nav Home/Runs/Projects + live Recent-runs; mobile drawer + bottom tabs), opt-in behind `localStorage es:console='1'` (`App.tsx`; default OFF → the IDE chrome stays byte-identical). Wears the `ide-root` token scope so it follows the theme; every existing protected surface renders unchanged in its `<Outlet/>`. (6) **`console/ConsoleHome`** — the dashboard at `/home` under the flag (replaces `IdeWelcome`): a Start-a-run hero · **Needs your attention** (plan gates + failures) · **Active runs** (live) · **Recent runs** · **Projects**; live-refreshes every 12s while anything's in flight. Reuses `IdeBadge`/`statusKind` + `runTitleFor`/`relTime`. Full `npm run build` green. (7) **Build-my-Spec → suggest-first** (#8): `prompts/conversation-system.md` rewritten from interrogate-first (1–2 clarifying Qs + a blocking 5-option visual-theme question) to **propose-first** (infer a concrete spec + clearly-marked assumptions, then invite changes); `signal/components/SpecChat.tsx` now **auto-proposes on open** when a draft exists (the user sees their idea, then the agent's proposed spec — no empty box, no question barrage) + suggest-first empty-state/placeholder copy. (8) **Plan + Timeline unified** (#6): new `ide/RunTimeline` — one vertical, status-driven step timeline (pending / running / done / failed dots) shared by the **plan gate** (`IdePlan` — the bland numbered task list is now a timeline) and the **result Timeline tab** (`IdeRunResult` — the step view prepends the existing Gantt). Same visual at the gate (all Pending) and during/after a run (steps light up). `tsc` + `eslint` + full build green. (9) **Chat UX** (#7): the project chat's single-line `<input>` became a multi-line `<textarea>` (Enter sends · Shift+Enter for a newline) — the run chat was already a textarea. Deeper chat-UX specifics to be pinned by the upcoming screen-wise audit.
- **Run-detail Logs tab restored (2026-05-26)** — `ide/IdeRunResult.tsx` gained a **Logs** tab (in `TABS`, lazy-fetched on open). The live log previously only existed as the ephemeral in-memory SSE console on the in-progress `IdeLive` view (`IdeSurfaces.tsx`) — `IdeRunResult` never subscribed to SSE, so the log vanished once a run finished/reloaded. The new tab reads the **persisted 24h Redis replay** via `api.getRunEventLog` → `GET /api/runs/{id}/event-log`, formatted with per-type icons + colours + timestamps (`logIcon`/`logMessage` helpers handle both the flat replay shape and the live `{type,data}` shape). See [`RL-2026-05-046`](../docs/reason-log/2026-05.md).
- **Repos card: fast Sync vs explicit Regenerate (2026-05-24)** — `ide/IdeProjectTabs.tsx` `IdeProjectRepos` split the per-repo actions: **Sync** is now a fast metadata-only refresh (backend `syncRepo` was dropped from `@Transactional` + no longer fans out an LLM-driven arch regen inside the request — fixed a connection-pool exhaustion / multi-minute hang), and a new **Regenerate** button calls `api.regenerateRepoArchitecture(projectId, repoId)` → `POST /api/projects/{id}/repos/{repoId}/regenerate-architecture` for the explicit codemap + per-repo arch rebuild. Tooltips disambiguate (Sync = metadata only; Regenerate = LLM call, can take a minute). See [`RL-2026-05-026`](../docs/reason-log/2026-05.md).
- **Repo card: real Language + Size + clickable PR chip (2026-05-23)** — `ide/IdeProjectTabs.tsx` `IdeProjectRepos` showed Language + LOC as "—" (the `ProjectRepoDto` has no `language`/`loc` fields) and a dead open-PR chip. Language now derives from the repo's existing `detectedStack` JSON (`{language,…}` via a null-safe `stackLanguage` helper); **LOC → Size** reads the existing `sizeKb` (KB→`MB`/`KB` via `fmtKb`); the "{n} open PR" chip links to `https://github.com/<owner/repo>/pulls` (new tab, `↗`), falling back to a plain badge when the repo full-name isn't `owner/repo`-shaped. Pure frontend — no DTO/backend change. Shipped alongside the backend codemap/arch regenerate-loop fix on the same branch. See [`RL-2026-05-025`](../docs/reason-log/2026-05.md).
- **Integrations token-entry restored — GitHub PAT + Jira / Confluence / Bitbucket (2026-05-23)** — `ide/IdeSettings.tsx` `IdeIntegrations` rendered status pills + the GitHub-App-install / Slack-connect actions only; the per-user credential forms were lost when the Signal `account/MiscAccountPages` `IntegrationsPage` was deleted in the same-day cleanup, so there was no way to paste API tokens (founder report: "no option to add github, JIRA, confluence tokens"). Restored a provider-keyed `PromptModal` (the primitive is already imported here): **GitHub personal access token** + owner (`updateGithubSettings` — net-new vs the Signal page, which only had the App-install flow), Jira / Confluence (base-URL + email + API-token → `updateJiraSettings` / `updateConfluenceSettings`), Bitbucket (workspace + repo + username + app-password → `updateBitbucketSettings`). Connected pills now read the `getIntegrationStatus` sources **OR** the per-user `AuthUser` flags (`hasGithubPat` / `hasJiraToken` / `hasConfluenceToken` / `hasBitbucketAppPassword`), and `setUser(normalizeAuthUser(...))` refreshes them after each save (the helpers return the fresh user). Pure frontend — the `/auth/settings/{provider}` endpoints + validate variants already existed. tsc + eslint (0 warnings) + prettier + vite build green. See [`RL-2026-05-020`](../docs/reason-log/2026-05.md).
- **Signal-page deletion + App.tsx ternary collapse (2026-05-23)** — finished "remove Signal completely": collapsed every dead `ide ? <IdeX/> : <SignalX/>` ternary in `App.tsx` to the direct IDE component (dropped the `const ide = true` flag + the `protectedChildren(ide)` param), repointed bare no-id `/live` + `/result` to `/runs`, and **deleted 22 orphaned `signal/pages` files** (run-loop: Home/AllRuns/Compose/Plan/Live/Result; all of `project/` incl. its `ProjectTabs`; all of `account/` incl. Billing/Plans/MiscAccountPages) + the dead `signal/components/Shell.tsx`. Verified no remaining importers (whole-tree grep), build/tsc/lint/prettier clean, and live-smoke-tested every protected route + the new bare-edge redirects in the browser. Surviving `signal/pages/`: AuthPages · AuthCallbackPage · AuthRecoveryPages · ExtraPages · LegalPages · MiscPages (Admin + Shared) — public/admin only. The 2026-06-20 cleanup later deleted the stale Signal-era exports that still lived inside `ExtraPages.tsx`, `LegalPages.tsx`, and `MiscPages.tsx`.
- **Signal-removal waves (2026-05-23)** — ported the bulk of the Signal-fallback routes IDE-native so `signal/pages/` can eventually be deleted. **Wave 1** (`ide/IdeSystem.tsx` + `ide/IdeDiscovery.tsx`): notifications / search / more-menu / audit / empty-project + insights / library (+detail) / migrations (+detail) / spec-templates. **Wave 2** (`ide/IdeOrg.tsx`): api-keys / org-members / org-settings — the last reproduces the full Enterprise org surface (AI-provider keys with write-only inputs + Connected/Not-set pills, the **F3 model-matrix grid** per-tier×provider selects defaulting to "Default · <yaml model>" + editable only for ENTERPRISE, external-sharing toggle, profile/seats/SSO/suspend/audit/compliance). All three new files eslint/tsc/prettier clean; F3 grid + AI-keys live-verified against the local backend as an ENTERPRISE admin (12 populated editable selects, defaults matching the YAML matrix). **Wave 3** (`ide/IdeBilling.tsx`): billing dashboard (subscription summary, runs-used progress, invoices, payment-method note) + plans (FREE/TEAM/ENTERPRISE cards, monthly/yearly toggle, gateway checkout) — faithful re-skins binding the run cap to the authoritative tier/permissions (the analytics/billing endpoint reports a stale per-org limit — e.g. FREE/5 for an ENTERPRISE org — so it's used only for gateway/renewal/invoices) and preserving the subscribe→gateway redirect verbatim. Live-verified both surfaces as ENTERPRISE (plans grid w/ CURRENT+RECOMMENDED badges; billing shows Subscription active · 0/∞). Remaining fallbacks: just the `/admin/*` sub-routes (+ public auth/marketing/legal pages, by design).
- **IDE-only switch + IDE polish + strict cleanup (2026-05-22, later same day)** — (1) **IDE is the only chrome**: `App.tsx` hard-mounts `IdeWorkspace`, `useUiStore.initUiMode()` forces `'ide'`, the status-bar "Signal UI" + Account "Interface" toggles + `toggleUiMode` were removed. Signal pages stay as route fallbacks (auth/billing/org-settings/legal/discovery) until ported. (2) **VS Code-style file icons** (`IdeIcons.tsx` — Material/Seti-style per-language glyphs + folders) + **`title`/`aria-label` tooltips** on every IDE icon-only control. (3) **Admin → Ops**: feature flags moved under the Ops tab, made super-admin-updatable (`adminUpdateFeatureFlag` → `PUT /admin/feature-flags/{key}`) + collapsible; notification-prefs collapsible. (4) **Contact/Feedback** form in the Account surface → `submitContactForm` (`POST /api/contact` → admin@executespec.ai). (5) **Enterprise per-run model pin (Beta)** — `IdeCompose` "Model · Beta" selector → `RunRequest.modelName`, routed via `RunModelOverrides.withRunPin` (overrides org matrix + YAML for the run). (6) **Login** brand panel is now a VS Code editor mock (`AuthLayout.tsx`). (7) **Strict Google-TS cleanup** — eslint 49 → 0 warnings (unused imports, non-null guards, async-handler escape hatches) across 21 files. Companion backend: conservative dead-code removal (6 private symbols) + single-seat TEAM + FREE monthly quota. Live-verified as admin/ENTERPRISE; surface test passed (project create → arch gen → run-to-plan-gate).
- **UX assessment + conversion-plumbing fixes (2026-05-22)** — historical UX assessment artifacts were removed after consolidation. Verdict: both chromes were functionally broad; the gaps were consistency + conversion plumbing, not missing features. Later dead-code cleanup removed the abandoned Signal-era glossary/usage modal primitives after their routes moved IDE-native.
- **Backend×UI feature audit + Bucket A restore (2026-05-22)** — historical feature-inventory artifacts were removed after consolidation. Found two losses: backend capabilities surfaced in no chrome, and dropped Signal→IDE affordances. **Wave A1 (complete, both chromes):** (1) run-management actions (fork / archive / unarchive / soft-delete) on the run-detail header — `ResultPage` (TopBar IconButtons + `ConfirmModal` for delete) and `IdeRunResult` ("What now" row), surfacing `forkRun`/`archiveRun`/`unarchiveRun`/`softDeleteRun`; (2) **PR review-comment inbox** (`signal/components/PrCommentInbox.tsx`, shared `variant=signal|ide`) on the run-detail PR tab — lists PENDING inbound comments with Dismiss + Fix (apply-as-fix), surfacing `getPrComments`/`dismissPrComment`/`applyPrComment` (path param is the inbox ROW id, not GitHub commentId); (3) **plan revision** on the gate — feedback produces a structured `plan-revision` handoff and starts a separate run through `/compose`. The composer now restores both the spec and `projectId`, discovers that project's repositories, and preserves the code boundary. The retired `/projects/:id?compose=1` navigation was invalid because the project landing route only honours `location.state.compose` and redirects projects with work history to Pulse. All dark endpoints; archive round-trip + pr-comments shape verified live.
- **UX overhaul — Integrations + Admin IDE-native (2026-05-22)** — `ide/IdeSettings.tsx` adds `IdeIntegrations` (GitHub / Slack / Jira / Confluence / Bitbucket rows from `getIntegrationStatus` + `getSlackStatus` + `getGitHubAppStatus`, with Install-app / Connect actions) and `IdeAdmin` (activation funnel read from `getActivationFunnel().stages[KEY].windowed` — the canonical 6-stage funnel — + tier lifecycle + 27 feature flags). Wired into `App.tsx` `/integrations` + `/admin` behind the `ide` flag. With the prior project-workbench + account rebuilds, only billing / plans / org-settings remain on the Signal fallback. Browser-verified against the live backend with admin creds (funnel 11/6/10/3/10/0; both light + dark themes).
- **UX overhaul — IDE project workbench (2026-05-22)** — all 10 project sub-tabs IDE-native: `ide/IdeProjectTabs.tsx` (`ProjectTabs` strip + `IdeProjectPulse` / `IdeProjectRuns` / `IdeProjectRepos`) + `ide/IdeProjectMore.tsx` (`IdeProjectChat` / `IdeProjectCode` / `IdeProjectArchitecture` / `IdeProjectMembers` / `IdeProjectActivity`) + `ide/IdeProjectSettings.tsx` (`IdeProjectSettings`) + `ide/IdeProjects.tsx` (health cards) + `ide/IdeProject.tsx` (project composer w/ repo scoping). Canonical `repoDisplayName` / `repoIdFor` from `signal/lib/runUtils` fix the SHA-vs-name bug; loaders on every fetch.
- **UX overhaul — real IDE workspace (2026-05-22, RL-2026-05-017)** — `ide/IdeWorkspace` (activity bar + Explorer w/ live runs/projects + editor + status bar + ⌘K palette) with net-new core surfaces in `ide/IdeSurfaces.tsx` (`IdeWelcome`/`IdeRunResult`/`IdeCompose`/`IdeLive`) + `ide/IdeKit.tsx` (from-scratch code viewer + command palette + tokenizer). `App.tsx` renders a mode-specific route subtree. Replaced the Slice-1 reskin (`ChromeShell`/`IdeShell` deleted) after founder feedback it was "half baked." Browser-verified with live data + ⌘K + switch-back.
- **UX redesign Slice 1 — A/B chrome switch (2026-05-22, RL-2026-05-016)** — original A/B switch + `useUiStore.uiMode` + Account → Preferences "Interface" toggle. Superseded by RL-017's real workspace.
- **Org model-matrix override grid (2026-05-22, PR #159, F3)** — `IdeOrgSettings` "Model matrix" section: per-tier cards (planning/workhorse/lightweight) × provider `<select>`s, each defaulting to "Default · <yaml model>" with the provider's registered models as options. Reads/writes `getOrgModelMatrix` / `updateOrgModelMatrix` (`GET/PUT /api/org/me/model-matrix`). Editable only for ENTERPRISE (`view.editable`); read-only with an upgrade note otherwise. Backend resolves the override at `ModelResolver.lookupModel` via a run-scoped ThreadLocal.
- **Org AI-keys settings panel (2026-05-22, PR #159; current Gemini darking updated 2026-07-02)** — `IdeOrgSettings` owns the "AI provider keys" section. Buyer-facing rows now exclude Gemini while `ModelAccessService` keeps `gemini`/`google` disabled after the 2026-07-02 provider matrix failure; active visible rows are Anthropic / OpenAI, with OpenRouter / DeepSeek / Fireworks gated to the higher/provider-eligible surfaces. Backend treats a blank value as "leave unchanged" (was: clear), so one-provider saves don't wipe the others (`OrgServiceAiKeysTest`). First UI for org-level BYOK keys (previously API-only). UX is placeholder pending a design pass.
- **Signal P0/P1 punch-list (2026-05-16, PR #138)** — VerdictPill threshold aligned at ≥85; `Members · -1` regression hardened (ProjectTabs clamps counts ≥0 + reads real dashboard fields + Architecture promoted to a tab); /audit error message branches on tier+role; monthly run cap surfaced on /home; Signal Breakdown distinguishes 0 from "not measured"; Activity feed + project memory poll-refresh every 30 s; "Try another provider" row on Result page; runTitle preferred in list rows; SkeletonRow loaders on initial fetches; scroll fix (html/body/.signal-shell/.signal-main locked at 100dvh + `.signal-content`/`.signal-feed` get `min-height:0` so `overflow-y:auto` actually scrolls inside the Feed); ConfirmModal/PromptModal swap on all destructive surfaces; CostProgressBar on LivePage; Plans 3-col on desktop; LivePage hero label maps status → human phase; `external_sharing_enabled` UI toggle on Org Settings + invite-card gate on Project Members (V198).
- **PR refresh button** also polls CI check-runs alongside open/merged state (PR #106 / V186, 2026-05-11).
- **SPA fallback** for 4-segment routes (e.g. `/projects/:slug/runs/:runShort/...`); favicon redirect; V3 chat actions restored; file scope toggle.
- **RunDetail auto-refresh** — files refresh every 5s while non-terminal (was: only on RUN_STATUS SSE). Folder tree replaces flat list of changed files. Goal / userRequest expandable with `RunSpecBlock`.
- **JetBrainsMono unification** + 11 audit fixes across login + dashboard + project surfaces (PR #108, 2026-05-11).
- **Historical glossary primitive cleanup** — the old glossary component/dictionary was later removed when the protected Signal surfaces were retired.
- **PR Review autofix + Tech-debt fix + Code Review autofix** wired through `FindingPatchSubmitter` in the backend; UI dispatch buttons in their respective panels.
- **External project sharing UI** — invite popover + share-link popover on ProjectMembersPanel + public `Shared*Page` components.
- **VerdictPill rollout** — numerics on ValidationReportPanel / ScoreCard / SignalBreakdown demoted to disclosure; pill leads.

## Public-source cleanup (2026-10-17)

`frontend/public/` is the sole source of public static assets. Vite copies them into the ignored
`src/main/resources/static/` build tree. The unused Radix Tabs, class-variance-authority, cmdk,
d3, framer-motion, qrcode.react, recharts, and @types/d3 dependencies are removed after an import
inventory; no active route or shared primitive imports them. Generated audit/result captures are
local artifacts rather than application sources.

## Session and action ownership repairs (2026-12-10)

`lib/authSession.ts` owns the identity epoch and access-token writes. `api/transport.refreshSession`
is the shared cookie-refresh flight for API retry, auth hydration and OAuth callback. Rotation does
not change actor identity; login, logout, clear and adoption invalidate older work. Preserve the
unconfirmed-logout marker and transient-failure distinction. Async permissions/hydration must
check their initiating epoch before publishing. `useSessionGeneration` supplies React boundaries;
run/SSE caches clear and live SSE effects stop when the identity changes. Browser-managed cookie
response ordering and cross-tab coordination still need separate qualification.

JSON/text requests use one deadline through headers, body, refresh wait and retry. Ambiguous
post-dispatch failures retain the original hashed mutation intent/key, including cancellation and
invalid response JSON. A session change while hashing prevents dispatch. This deadline does not
apply to dedicated long-lived agent streams; do not add implicit fresh-key retries.

Result, project compose/settings and PR inbox state is owned by an immutable actor/resource
component key. Navigation invalidates cached evidence and pending consent. `ide/InlineRunDiff.tsx` owns inline agent diff state and proposals. Its
ownership also includes the accepted workspace generation when available; Content/copy uses the
bounded head body, not interleaved diff rows. Legacy/PATCH workspace identity is not fabricated.
Project compose requires successfully loaded repository scope before submission. Empty loaded
scope retains existing seed-only semantics. Paused runs retain result-owned recovery controls.
Only explicit PASSED acceptance outcomes count as passed. Filename icon factories use own-key
lookups so ordinary repository names cannot select inherited object properties.

Validation and remaining review findings are recorded in the local root repair reports. These
changes preserve endpoint bodies, idempotency headers, approval/publication gates and both workflows;
passing unit/jsdom checks do not claim live-provider or browser acceptance.

## Actor storage and result evidence

Actor-owned drafts, project handoffs and hidden-decision preferences use versioned keys partitioned
by user and organization. Legacy unowned keys are not adopted. Session identity changes remount
agent/decision surfaces and clear transient UI content while preserving appearance preferences;
token rotation preserves identity. Backend access checks remain authoritative.

Result reconciliation invalidates pending confirmation and cached/lazy evidence before refetching.
Mutations share a synchronous latch, and rebuilding a settled preview restarts polling. Stale or
explicitly mismatched-generation validation reports cannot supply current scores/artifact totals.
Absent build/cost evidence remains unknown; explicit zero remains measured zero. Legacy reports
without freshness bindings retain compatibility and are not claimed to prove exact generations.
