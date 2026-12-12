# Package: `auth`

## Security filters must not force JPA at construction (2026-08-09)

`JwtAuthenticationFilter` is a servlet `Filter` (a `ServletContextInitializer`), so Spring
instantiates it — and everything in its constructor graph — during embedded-web-server creation in
`onRefresh()`, BEFORE the shared JPA `EntityManagerFactory` singleton is initialized in
`finishBeanFactoryInitialization()`. A hard constructor dependency that transitively reaches a Spring
Data repository therefore forces the EntityManagerFactory too early and crash-loops boot under
`prod,gcp` (`UnsatisfiedDependencyException` → `jpaSharedEM_entityManagerFactory` not ready; Tomcat
never starts). This happened when `JwtUtil` gained a direct `FeatureFlagService` dependency for the
force-logout epoch check (`FeatureFlagService.@PostConstruct` loads its cache from a JPA repo). Fix:
`JwtUtil` injects `ObjectProvider<FeatureFlagService>` and resolves it lazily in `isTokenValid`, on
the request path. **Do not inject a JPA-backed bean (directly or transitively) into any
Filter/`ServletContextInitializer` constructor** — use `ObjectProvider`/`@Lazy`. `MigratedSchemaBootSmokeTest`
runs `webEnvironment = RANDOM_PORT` (real servlet container) so this ordering regression fails CI;
`JwtUtilLazyFeatureFlagTest` pins the lazy resolution at the unit level.

## Run completion email semantics (2026-08-02)

Completion email consumes server-owned `RunTerminalOutcome`. Controlled budget, policy,
validation, and cancellation outcomes are not internal errors; raw exceptions are never rendered.
Spend/publication impact is stated only when known, and preferences link to
`/settings?section=notifications`.

Auth, account, org, project, RBAC, PAT, OAuth, and user-level client preferences.

## Token purpose (RR-128)

- Every JWT declares `token_use` — `access`, `refresh`, or `sse` — and each consumer validates the
  exact purpose it accepts. `JwtUtil.isAccessTokenValid` is the ONLY validator the auth filter may
  use; `isRefreshTokenValid` is the only one rotation and logout may use.
- `isTokenValid` proves signature/expiry/invalidation ONLY. It is not an authorization decision; do
  not call it directly from a new consumer.
- Legacy tolerance is narrow: a token with no `token_use` authenticates only when it also carries
  neither `type` nor `scope`. A legacy refresh or SSE token is still rejected as a bearer.
- Reason: a refresh cookie value, and a 5-minute SSE token deliberately designed to be safe in URLs
  and logs, were both accepted as full-authority `Authorization: Bearer` credentials.
- Browser logout blocklists the presented refresh JTI and advances the user's
  `tokenInvalidatedAt`, invalidating both access and refresh JWTs minted before logout. Refresh
  rotation uses the narrower JTI-only revocation path so it does not invalidate the newly issued
  session.
- Newly minted JWTs also carry the additive ISO-8601 `issued_at` claim because JWT NumericDate
  `iat` is whole-second precision. Invalidation comparisons prefer `issued_at` and fall back to
  `iat` for legacy tokens, so a re-login in the logout second works without allowing an older token
  through the epoch.

## Uniform 401/403 JSON error contract

- `JsonAuthenticationEntryPoint` (401) and `JsonAccessDeniedHandler` (403) are both registered on
  `SecurityConfig`'s `exceptionHandling` and share one backend-path boundary (`/api`, `/actuator`,
  `/webhooks`, `/oauth2`, `/login/oauth2`). Backend paths receive the stable envelope
  `{timestamp, status, error, message, path}`; SPA paths keep their pre-existing redirect (401)
  or container error page (403).
- The 403 body uses the established `error="forbidden"` slug (same as
  `ValidationAdvice.slugForStatus(403)`) with a fixed `message="Access denied"` — never the
  triggering exception's message, class name, or any internal detail. Filter-level URL-rule role
  denials (e.g. `/api/admin/**` without SUPER_ADMIN) previously leaked Spring's default error
  body, which differed in shape from the 400/401 contract; method-level denials already flowed
  through `ValidationAdvice.onAccessDenied` and stay unchanged.
- Pinned by `JsonAccessDeniedHandlerTest`, which asserts the 403 field set equals the 401 entry
  point's field set byte-for-byte.
- The PAT-capability rejection in `JwtAuthenticationFilter.authenticateWithPat` reuses
  `JsonAccessDeniedHandler.writeForbiddenBody` (message "PAT scope does not permit this action")
  instead of `sendError`, so scoped-PAT API consumers get the same envelope — the last 403
  producer that leaked the Boot default body (2026-08-05 live-verification residual). Pinned by
  `JwtAuthenticationFilterPatTransportTest.patScopeDenialWritesTheUniformForbiddenJsonBody`.

## Signing-secret boot gate (RR-858)

- `JwtSecretValidator` runs on `prod`, `dev` AND `benchmark`. Shared deployments are reachable and
  hold real accounts and provider credentials; only `local` is unguarded.
- It checks secrecy as well as strength: `COMPROMISED_SECRET_DIGESTS` pins the SHA-256 of every JWT
  secret this repository has ever shipped as a committed default. Entries are permanent — never
  delete one, and never reintroduce a burned plaintext to source, including "for the deny-list".
  `app.jwt.denied-secret-sha256` extends the list with digests only, and ships empty.
- A shared environment with no `JWT_SECRET` now FAILS TO BOOT. That is intended; there is no
  built-in fallback to silently sign with.

## Password reset (RR-127 / RR-1336)

- `forgotPassword` is unauthenticated and therefore must never mutate a credential. It mints an
  expiring, single-use capability, persists only its SHA-256 digest in `email_token.token`, and
  mails a link. It previously replaced the account password with a generated temporary one and
  emailed the plaintext, so anyone knowing an address could lock the owner out on demand.
- `resetPassword` claims the token atomically (`EmailTokenRepository.claimIfUnused`) BEFORE touching
  credentials, then stamps `tokenInvalidatedAt` so sessions minted with the old credential die.
- The response is unconditionally successful for enumeration resistance.

## OAuth session handoff (RR-130 / RR-1334)

- No credential appears in the OAuth redirect URL. `OAuthSuccessHandler` sets the HttpOnly
  `refresh_token` cookie (Path `/api/auth`, `SameSite=Lax`) and redirects with `?oauth=1`; the SPA
  callback trades it for an access token via `POST /api/auth/refresh`. Never reintroduce `?token=`
  or `?refresh=`.

## Org invitation acceptance (RR-221 / RR-222)

- Acceptance requires the authenticated account's canonical email to equal the invited address —
  the bearer token alone confers nothing, including on the idempotent already-ACCEPTED path.
- `PENDING -> ACCEPTED` is claimed atomically via `OrgInvitationRepository.claimPending` BEFORE any
  membership or project access is created; exactly one caller can win a token.

## Org membership is authoritative (RR-210)

- `app_user.org_id` is a denormalized pointer, not an authority. A missing/inactive `org_member` row
  fails closed: `RunVisibilitySpec` falls back to own-runs-only and `TierPermissionService` falls
  back to the solo permission set. Never default an absent membership to a role.

## SSO enforcement is unimplemented (RR-252)

- `PUT /api/auth/sso/config` refuses `enforced=true` with `501 NOT_IMPLEMENTED`, and `SsoConfigDto`
  reports `enforcementSupported=false`. No authentication route consults these columns, so the
  platform must not advertise the control. Do not re-enable until domain/IdP binding, verified login
  method, session/PAT revocation and break-glass all exist with negative tests.

## Auth Source

- `JwtAuthenticationFilter` tags authenticated requests with `executespec.auth.source`.
- Values are `JWT` for browser/OAuth/JWT sessions and `PAT` for `es_pat_...` programmatic sessions.
- Server-only capabilities that require a local approval-capable client, currently `POST /api/runs localExecution=true`, must accept only `PAT`.
- Normal RBAC still comes from the same `AppUserDetails` regardless of JWT or PAT.
- PAT scopes are enforceable capabilities, not display metadata. Legacy `full` rows remain
  compatible; a new request with no explicit scopes receives the least-privilege client set
  `api:read,runs:write,projects:write,agent:write,settings:write`. Billing, token management,
  `/api/admin/**`, `/api/v2/test/**`, and unknown mutations require an explicit capability or
  `full`. The filter stamps resolved token id/scopes request attributes after authorization.
- The exact repository collection mutation `POST /api/repos` is a `projects:write` capability, as
  are repository descendants. Keep exact collection paths pinned separately from descendant
  prefixes so a least-privilege CLI PAT reaches the same attach admission path as browser JWT.
- Boundary-crossing agent routes require the UNION of both capabilities, decided before the generic
  `/api/agent/` prefix rule: `POST /api/orchestrator/turn/confirm` creates a billable run and needs
  `agent:write` AND `runs:write`; `/api/agent/sessions/{id}/writer/**` mutates files on the caller's
  machine and needs `agent:write` AND the new `local:write`. `local:write` is deliberately excluded
  from `CLIENT_DEFAULT_SCOPES` — a chat-capable token is not a local-filesystem writer — so a token
  that wants the writer seam must request it explicitly. `full` tokens are unaffected.
- Device-cap LRU revocation is returned in `CreatedToken.autoRevokedTokenIds` and the controller
  appends one `USER_PAT_AUTO_REVOKED` audit event per displaced token.
- Resolving a stale PAT updates `last_used_at` through a narrow active-row update. That modifying
  repository query owns its transaction; do not rely on a caller transaction because
  `JwtAuthenticationFilter` invokes the resolver directly on the request path.

## Provider Preference

- `app_user.preferred_ai_provider` is the cross-surface default provider for web, CLI, and VS Code.
- `GET /api/auth/me/provider-preference` reads it; `PUT /api/auth/me/provider-preference` updates it.
- Explicit provider input on a run, chat turn, project create, or project settings update is remembered here.
- Missing provider input should resolve through `AiProviderPreferenceService` before falling back to project or YAML defaults.
- Legacy `GOOGLE` input is accepted as `GEMINI`; persistence should use canonical enum names.

## BYOK credential mutation

- User and org provider-key PUTs are patch-style: null/blank fields leave existing credentials
  unchanged because the Web UI saves one provider at a time.
- Destructive removal is explicit and provider-scoped: `DELETE
  /api/auth/settings/ai-keys/{provider}` for personal keys and `DELETE
  /api/org/me/settings/ai-keys/{provider}` for org keys.
- Both revoke paths are authenticated, tier/role gated, secret-free in their response and append an
  audit event (`USER_AI_KEY_REVOKED` or `ORG_AI_KEY_REVOKED`). Never reintroduce blank-means-delete
  semantics; it can erase unrelated providers through positional client payloads.
- Credential removal intentionally invalidates subsequent dispatch through V282 current-credential
  re-authorization. Existing execution snapshots do not preserve plaintext credentials.
- Programmatic credential mutation requires the explicit `credentials:manage` PAT capability. It
  is excluded from client-default PATs; routine CLI/device tokens cannot replace, validate or
  revoke user/org provider, SCM, Jira or Confluence credentials or change org key-source mode.
  Legacy `full` tokens remain compatible.
- AI-key validation sends Gemini keys only in `x-goog-api-key` and returns bounded status messages;
  raw provider/transport exception text and credential-bearing URLs are forbidden.

## External credential validation

- Every server-side credential-validation probe (personal and org GitHub / Jira / Confluence /
  AI-provider checks) goes through `auth/service/ExternalConnectionValidator`. Controllers must not
  open their own `HttpClient` against a caller-supplied base URL.
- Policy: HTTPS only, no URL-embedded credentials, no CR/LF in headers, every resolved address must
  be public unicast (loopback / any-local / link-local / site-local / multicast / CGNAT / IPv6
  unique-local / IPv4-mapped equivalents refused).
- The TCP connection is pinned to the exact validated `InetAddress` while TLS SNI + hostname
  verification still run against the original hostname, so a second DNS answer cannot be substituted
  between check and connect.
- Only the HTTP status line is read (1 KB cap); the body is never buffered and redirects are never
  followed. Callers receive a coarse category (`OK` / `TARGET_NOT_ALLOWED` / `HTTP_ERROR` /
  `UNREACHABLE`) — never an exception message, resolved address, or other transport detail.

## Personal Access Token lifetime

- A PAT always has a bounded lifetime. Omitting `expiresInDays` applies
  `PersonalAccessTokenService.DEFAULT_EXPIRY_DAYS` (90); the maximum accepted is `MAX_EXPIRY_DAYS`
  (365). There is no "never expires" PAT.

## Project membership

- `GET /api/projects/{id}/member-capabilities` publishes the effective per-action authority
  (`canManageMembership`, `canManageShareLinks`, `canInviteExternal` + `inviteBlockedReason` of
  `TIER` / `ROLE` / `ORG_EXTERNAL_SHARING_DISABLED`). Clients must read it rather than re-deriving
  membership authority from a single role, because membership admin and share-link admin are two
  different server guards.
- `PUT /api/projects/{id}/members/{userId}` changes an existing member's role, with the same
  last-admin guard on demotion that `removeMember` applies on removal. `POST .../members` now
  returns 409 on an existing membership instead of silently no-op'ing with 201.
- `ProjectMemberDto` carries `external` and `homeOrgName` so cross-org collaborators are
  distinguishable from employees on the members screen.
- External-invite entitlement resolves through `TierEnforcementService.resolveUserTier` +
  `TierEnforcementService.isPaidTier`; never hardcode a tier-name allow-list.

## Data Export

- `GET /api/auth/me/data-export` is a ZIP-only personal-data export. Browser/download clients should send `Accept: application/zip`; JSON-default clients receive a clear `406` body with `error=data_export_requires_zip_accept` instead of a misleading route miss.

## Local CORS

- `SecurityConfig.corsConfigurationSource()` trims comma-separated `app.cors.allowed-origins` entries before registering them. The local default includes `http://localhost:5173`, `http://127.0.0.1:5173`, `http://localhost:5174`, and `http://127.0.0.1:5174` so concurrent Vite worktrees can authenticate through the browser without `Invalid CORS request`.

## OAuth Return URLs

- Google/GitHub login is enabled only for `local` and shared `dev`. Local credentials live in the
  ignored `application-local.yml`; shared dev credentials must be supplied through the
  operator-managed deployment environment. Production and benchmark profiles do not declare social-login registrations.

- Browser OAuth success uses `auth.oauth.app-return-url` (`APP_SURFACE_RETURN_URL`, defaulting to `app.cors.app-return-url`) as the exact `/auth/callback` target. Do not use `app.mail.base-url` for OAuth; local backend-served mail links and Vite app OAuth callbacks can intentionally be different origins.
- Deployed profiles (`dev`, `benchmark`, `prod`) must pin non-local `auth.oauth.app-return-url` / `app.cors.*-return-url` defaults, and operator-managed deployment must upsert `APP_SURFACE_RETURN_URL`, `BUILD_SURFACE_RETURN_URL`, and `APP_MAIL_BASE_URL` from the resolved public URL. Otherwise OAuth and email links can silently fall back to localhost.
- `OAuthRedirectCookieFilter` stores a bounded strict same-origin application path (including query
  and hash) in the short-lived HttpOnly `es_oauth_redirect` cookie. It rejects schemes,
  authorities, protocol-relative/encoded-authority paths, backslashes and control characters, and
  clears stale cookies on authorize requests without a safe target. This preserves both protected
  web deep links and CLI / VS Code `/cli-login...` handoffs without creating an open redirect.
- `OAuthSuccessHandler` clears and revalidates the cookie once at callback entry, then appends it as
  the callback `redirect=` parameter on success or the login `redirect=` parameter on safe
  no-email, account-conflict, and generic failure paths. This lets the next sign-in attempt resume
  the same protected target without retaining a stale cookie. `OAuthRedirectCookieFilterTest` and
  `OAuthSuccessHandlerTest` pin the settings path/query/hash round trip, CLI handoff, failure
  recovery, stale-cookie clearing, and unsafe rejection.

## Tier Permissions

- `GET /api/auth/me/permissions` keeps the legacy `monthlyRunLimit` integer for backward compatibility, but clients must read `quotaModel`, `includedAiCredits`, `unlimitedAiCredits`, and `quotaDescription` to understand the active customer-facing quota boundary. Managed-key tiers such as FREE/PRO/PRO_PLUS report `quotaModel=MANAGED_AI_CREDITS`; BYOK/TEAM/ENTERPRISE report `OWN_KEYS_UNLIMITED`.
- Downgrades to managed-key tiers reset the organization to `keySourceMode=SYSTEM`. Key-source
  updates reject `OWN_KEYS`/`HYBRID` on managed tiers, and provider readiness/key resolution
  re-check effective tier so retained encrypted key columns cannot preserve BYOK authority.

## Org Lifecycle

- Registration bootstraps solo users into a personal org (`org.is_personal=true`) so project/run ownership always has an org boundary.
- `POST /api/org` converts the caller's personal org into a real team org instead of rejecting the request just because `AppUser.orgId` is already set.
- Conversion updates org profile fields, clears `is_personal`, stamps the creator as owner/admin contact, and self-heals a missing `ORG_ADMIN` membership row before returning `OrgDto.isPersonal=false`.
- Users already attached to a non-personal org still cannot create a second org through this endpoint; multi-org switching is not implemented.

## Team Access

- Org membership invites (`POST /api/org/invite`) are work-domain invites. Enterprise orgs always block consumer domains and enforce configured org domains.
- V253 pricing tiers: `PRO_PLUS` and `BYOK` are first-class tier values. BYOK ranks with Team for own-key/model-matrix capability as a single-person org. Team self-serve subscriptions require 2-20 seats.
- Project-only external collaborators use the separate V175 project invite surface (`POST /api/projects/{id}/invites`) and are controlled by `org.external_sharing_enabled`.
- Accepted external project collaborators inherit the highest active host-project org tier through `TierEnforcementService.resolveUserTier` / `EntitlementResolver.resolveTier`. This is an effective entitlement only: do not mutate the collaborator's personal billing tier. Removing the `ProjectMember` row naturally falls back to the user's own org/user tier.
- Project-scoped read surfaces must honor `ProjectMember` even when the caller's home `orgId` differs from the host project org. This includes project-filtered run lists, single-run reads for runs with `PipelineRun.projectId`, linked repo reads, and project chat. Write access remains stricter: use `ProjectAccessGuard.assertCanWrite` / `RunAccessGuard.requireRunWriteAccess` so `PROJECT_VIEWER` cannot mutate project or run state.
- Query-string credentials must never be promoted by `JwtAuthenticationFilter` into general
  authentication. PAT and normal JWT authentication are Authorization-header-only. The run and
  execution SSE controllers alone may consume a query token, and must validate `scope=sse` plus the
  exact resource identifier before subscribing.
- `DELETE /api/org/me/invitations/{id}` cancels pending/escalated org invites by marking them `EXPIRED` and writing an `INVITATION_CANCELLED` audit row.
- Project member add/remove accepts org admins and super admins in addition to project admins; `ProjectService.requireProjectAdmin` mirrors the controller/access-guard semantics.

## Append-only security audit (V292)

- `activity_audit` is a hash-chained security record, not a mutable application table. V292 installs
  a PostgreSQL trigger that rejects every UPDATE and DELETE; retention must therefore use an
  approved archival/partition procedure rather than row mutation.
- `ActivityAuditService.record` takes a transaction-scoped PostgreSQL advisory lock before reading
  the chain tail and assigning the next sequence/hash. The database, not a JVM-local monitor,
  serializes append order across instances.
- Project Chat confirmation issue/allow/deny/consume/replay/expiry/action-complete/action-fail events
  record secret-free scope identifiers and hashes. Bearer tokens, canonical target JSON, prompts,
  tool arguments/results, provider responses, and credentials must never enter the audit payload.
- Real PostgreSQL evidence covers V291→V292 upgrade, mutation rejection, idempotent rerun, and a
  concurrent two-consumer race yielding exactly one consume and one replay denial.

## Migration Trail

- `V215__personal_access_token.sql` creates hashed PATs for programmatic auth.
- `V237__provider_key_lanes.sql` adds DeepSeek and Fireworks BYOK lanes on `org` and `app_user`.
- `V242__user_preferred_ai_provider.sql` adds `app_user.preferred_ai_provider`.
- `V253__ai_credit_pricing_ladder.sql` refreshes Free/Pro/Pro+/BYOK/Team seed rows and restores Team's 2-seat minimum.
- `V292__project_chat_scoped_confirmations.sql` adds hashed, actor/tenant/project/route/target-scoped
  one-shot Project Chat authority and makes the existing `activity_audit` table database-append-only.

Organization OpenRouter keys follow the same configurable model-matrix entitlement as other BYOK
credentials: BYOK, TEAM, and ENTERPRISE may save the key. The provider-key UI and `OrgService`
enforce the same tier set; lower tiers remain rejected.

## Data-export field allowlist (RR-204, 2026-07-21)

`UserDataExportService` must NEVER serialize a persistence entity. It previously wrote the full
`Org` row and up to 200 full `PipelineRun` rows into `payload.json`: `Org` has Jackson-visible
getters for the DECRYPTED Anthropic / OpenAI / Gemini / OpenRouter / DeepSeek / Fireworks keys plus
the JIRA and Confluence API tokens, and `PipelineRun` exposes the decrypted GitHub PAT and Bitbucket
app password. `@ToString.Exclude` is not JSON redaction, and the bundle README explicitly claimed
these were excluded — so any authenticated org member could download all shared org credentials.

Every section (`orgs`, `projects`, `runs`, `notifications`, `billing.*`) is now built by an
explicit, deny-by-default `export*` projection. Adding a field to an entity does NOT add it to the
export. `UserDataExportServiceTest.payloadJson_neverContainsOrgOrRunCredentials` is the secret
canary: it populates every credential field on the org and run rows and asserts no value survives.
The pre-existing redaction test only ever populated `AppUser` secrets, which is why this survived.

**Operational follow-up owned outside this change:** every org provider key, Atlassian token and
run-scoped SCM credential that could have been exported should be rotated, and access to
`GET /api/auth/me/data-export` audited.

## Missing-membership run reads (2026-12-10)

`RunAccessGuard.assertAccess` no longer derives organization-wide read authority from an
orphaned `AppUser.orgId`. Missing or unknown membership falls back to explicit run ownership
or project membership, consistent with the corresponding `RunVisibilitySpec` fallback.
Recognized organization roles and super-admin behavior remain. Analytics scope is a separate
caller-level authorization concern and is not qualified by these detail-read tests.

## Analytics membership authority (2026-12-10, repair batch 2)

`resolveAnalyticsScope` preserves GLOBAL only for SUPER_ADMIN. Tenant analytics requires a
recognized ORG_ADMIN/BILLING_ADMIN/DEVELOPER membership matching both principal user ID and
organization ID. Missing, unknown or mismatched membership fails with the existing 403 response.
The model-comparison and user-runs-summary controllers resolve this authority before querying
StateStore; an explicit project membership does not grant organization-wide aggregates.
`RunAccessGuardAnalyticsScopeTest` covers both callers and valid tenant/global routing.

## SSE credential authority (2026-12-10)

`JwtUtil.validateSseToken` shares the existing lazy global-epoch validation and accepts a current
user invalidation timestamp. SSE credentials require subject, issuance, expiry and exact resource
scope; legacy SSE purpose tolerance is retained. `SseSubscriptionAccess` reloads the active user
and membership for admission and each delivery check. Access-JWT fallback retains its expiry and
epoch checks; PAT fallback retains current persisted revocation/expiry and route scopes.
No JPA dependency was added to the early JWT/filter construction path. Global epoch propagation
still follows FeatureFlagService's Redis invalidation and 60-second fallback refresh.

## Verification and refresh grant consumption (2026-12-11)

Email verification locks the current user, permits only ACTIVE/PENDING_VERIFICATION and consumes
the existing expiring capability with `claimIfUnused` before activation. Both verification
entrypoints share this transition. Suspended/deleted accounts cannot be reactivated by an old link.
Refresh rotation locks the user before consuming the old JTI and mints access/refresh credentials
inside that transaction. Logout uses the same user-before-grant order and retains epoch revocation.
The controller only writes the returned cookie; response and cookie contracts are unchanged.

OAuth identity discovery selects IDs before loading a locked account, avoiding a stale entity in
the persistence context. New accounts and pending-account activation require provider-verified
canonical email; existing ACTIVE accounts with an exact stable provider identity retain login
compatibility. Email linking activates eligible pending accounts, and current suspended status is
never overwritten. No credentials are introduced into redirect URLs.

Audit writes normalize new createdAt values to microsecond precision before hashing, matching
PostgreSQL timestamp storage. Existing v1/v2 verification and historical rows remain unchanged;
this does not rewrite or conceal historical chain breaks. Real PostgreSQL roundtrip/chain tests
cover nanosecond input, alongside the existing legacy verification tests.
