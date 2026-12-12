# `security/` — chat-facing sanitization contracts

`InputSanitizer` owns prompt-injection/abuse scanning and exposes `normalize` so chat ingress stores
the exact NFKC, zero-width-free text that was scanned. A missing resolver or null level fails safe
to HIGH. `GuardrailLevelResolver` also fails safe to HIGH for missing, invalid, or unreadable flag
state and emits both a WARN and `executespec.security.guardrail.resolution_failures`.

`ContextSanitizer` treats repository/document/web/local context as untrusted data, neutralizes
instruction-like content, and redacts provider keys, ExecuteSpec/GitHub PATs, AWS key ids, bearer
tokens, generic secrets/passwords, and private-key blocks from outputs. `sanitizeException`
returns a bounded, secret-free description; chat/tool/SSE paths must never expose a raw exception
message.

`SafeWorkspacePath` is the shared path-containment boundary for framework-owned filesystem access
into customer-controlled trees (cloned repositories, run workspaces, generated test scaffolds). It
enforces relative-only paths, rejects dot/empty segments, proves canonical-root containment, and
rejects a symbolic link in any existing component; a not-yet-existing leaf is permitted only under an
already-validated existing parent. `requireSafeRelativePosixPath` is the SCM-side variant for
repository-relative paths written through a provider API where there is no local root to
canonicalize against. Every failure is a refusal — the write, read or delete does not happen and is
not redirected. Callers: `integration/RunContextComposer`, `context/ContextStore` (including the
destructive run-end cleanup), `context/ContextAgent`, `context/ContextAgentScanner`,
`context/ContextEvidenceBundleWriter`, `context/RunJournalStore`, `codereview/CodeReviewService`,
`testgen/TestWorkerAgent`, `folder/ExecutespecFolderWriter`, and `sandbox/SandboxContainerCommand`
(RR-328 — writable bind-mount admission was lexical, so a symlink inside the sandbox root
bind-mounted its target read-write into a customer-controlled container; it now proves containment
on disk and additionally requires the mount to exist already as a real directory, because a bind
path Docker creates is created root-owned and never passed through workspace preparation). It
duplicates the rules already in
`tool/PathSafety` and `deployment/WorkspaceFileService`; folding those two onto this helper is a
tracked follow-up owned by their respective lanes.

`dependency/DependencySecurityPolicy` is the guardrail-tiered gate on `npm` / `bun` / `pnpm` / `yarn`
install commands reaching `ShellSandboxPolicy`. Two of its claims were untrue and are corrected
(2026-07-21). **RR-247:** Yarn's `--immutable` was accepted as equivalent to `--ignore-scripts`;
it pins the lockfile and has no effect on lifecycle scripts, so MEDIUM/HIGH runs reported
"lifecycle-script RCE prevention" active while every `postinstall` executed. Suppression now requires
a control that actually suppresses — `--ignore-scripts`, `--mode=skip-build`,
`YARN_ENABLE_SCRIPTS=false`, or a truthy `NPM_CONFIG_IGNORE_SCRIPTS` — and `--immutable` counts only
as the lockfile flag it is. **RR-248:** registry allowlisting compared URLs with `startsWith`, so
`https://registry.npmjs.org.evil.example` passed; both the allowlist and the off-registry check now
parse the URI and compare scheme, host and effective port exactly, take path prefixes on a segment
boundary, and reject userinfo and unparseable URLs. Two gaps wider than those reports are also
closed: a leading `NAME=value` environment prefix used to make the whole install unparseable and
therefore unpoliced, and the off-registry pattern required `file://` so npm's single-colon `file:`
plus the `github:` / `gitlab:` / `bitbucket:` / `gist:` Git shorthands were never detected. This is
command-shape enforcement only — it is not a networkless unprivileged install sandbox, and the
preview build path (RR-385) executes dependency scripts through a different route this policy does
not see.

`SensitiveWorkspacePathPolicy` blocks credential-like workspace paths before tool output enters an
LLM context. `ReadFileTool` and `WorkspaceFileService` reject those paths, `SearchFilesTool` omits their hits and redacts
secret-shaped previews, and host `ShellSandboxPolicy` rejects explicit credential-file references;
shell output is redacted as a second boundary. `WorkspaceFileService` also rejects symbolic-link
reads and proves real-path containment, so run chat/file APIs cannot follow a repository link to a
host secret. Safe configuration templates remain inspectable. `WorkspaceFileService.readFileDiff`
applies the same policy plus `SafeWorkspacePath.requireSafeRelativePosixPath` before any head,
GitHub-fallback or `git show <baseSha>:<path>` read, so a credential file deleted from the head can
no longer be served back out of history as `FileDiff.base` (RR-859).

`ArtifactPublicationGuard` is the final, fail-closed egress boundary. It streams the complete Git
candidate set (tracked plus non-ignored untracked files) immediately before GitHub/Bitbucket push.
**RR-080:** a tracked entry is scanned from its INDEXED blob by object id through one long-lived
`git cat-file --batch` child, not from the worktree file, so a secret that was staged and then
overwritten or deleted on disk is still blocked; the worktree copy is scanned as well, because a
caller that stages after this gate publishes those bytes instead. **RR-081:** `ls-files -z` records
are parsed as raw bytes — the object id decides what is scanned and the path is only a bounded label,
so a non-UTF-8 tracked name cannot skip inspection, and an untracked entry whose name is undecodable
is refused (`UNDECODABLE_GIT_PATH`) rather than treated as absent. It also
scans every local or restored-GCS workspace ZIP member, and validates both newly generated and
historical project-export tarballs before download/publication. ZIP/TAR readers enforce entry-count,
per-entry and total-inflated limits, reject traversal and unsupported TAR entry types, and scan
member names plus streamed bytes. Git candidate enumeration is time- and output-bounded; gitlinks
scan their published path/metadata without recursively reading a submodule checkout. This closes
shell/local-hands and pre-existing-file bypasses around `WriteFileTool`/`EditFileTool`. Findings
expose only category and relative path; there is no request-controlled bypass.

Structured public/report responses scan their serialized JSON, while PDF/Markdown/archive downloads
scan the actual outbound bytes. Current Git publication candidates are covered; deleted credentials
reachable only through older local-only Git history are not recursively object-scanned.

## Workspace path redaction (2026-08-04)

`WorkspacePathRedaction` redacts server filesystem paths from customer-facing diagnostics. The
known-root pattern covers macOS/Linux user and temp trees plus the literal Linux deploy parent
`/opt/app`; the Spring bean form additionally redacts the exact configured `agent.workspace` root.
The path character class excludes quotes so redaction over a raw JSON string cannot corrupt the
document. Consumers: `PlannerFailureDiagnostic` (durable planner rejection evidence, via the static
known-root form with its legacy "[local path redacted]" label) and `api/RunMapper` (DTO-projected
task `failureReason`, `goalDoneness`, continuation decision/action JSON, and run-level goal proof).

## 2026-07-18 verification boundary

Publication/security focused tests pass 39/39 and the full backend regression passes 3,243/3,243
with zero failures/errors/skips. The local gate covers GitHub/Bitbucket current publication bytes,
legacy deployment pre-create, local/restored workspace ZIP, new/historical project-export TAR.GZ,
governed public/report DTOs, validation-report PDF/share compatibility, and authenticated Code Review
and generated Project Doc downloads.

Do not overstate this as deployed leak-proofing. A live seeded canary still must exercise each route.
Preview/container-image publication, process argv/logs, deleted historical Git objects, screenshots and
recordings (OCR/DLP), and outbound email bodies/attachments remain separate release controls. Those
residuals are explicit acceptance gates, not implicit coverage from `ArtifactPublicationGuard`.

## Publication inspection boundaries (2026-12-11)

Git enumeration uses separate NUL-framed tracked-index and untracked-path streams. Only the
tracked stream accepts stage metadata; ordinary tab characters remain part of untracked names.
Both streams share candidate-byte limits. A missing untracked candidate refuses publication.
ZIP directories must have empty bodies, and entry reads retain size and cooperative deadline
checks. These checks do not claim immutable filesystem snapshots or interruption of blocked I/O.
Private-key redaction covers the complete block, or the remaining text when a block is truncated,
while retaining newline counts. Example-like body text never exempts a detected private-key header.

## Dependency command policy
Explicitly disabled script controls are rejected. HIGH npm admission requires an explicit
chained audit. An inline audit level is insufficient. Command validation alone does not attest
that an isolated install or audit completed.


GitCommitTreeReader checks the prepared commit against the receipt tree and streams its blobs
through ArtifactPublicationGuard independently of HEAD, the index and the checkout. Gitlinks
publish their label and object identity only. This complements the workspace preflight and does
not certify unrelated historical commits.

For the HIGH audit requirement, the supported shape is a single install followed by
`&&` and an explicit audit from the same package manager. Additional shell segments
require separate commands. npm, pnpm, Yarn and Bun each have a dedicated audit grammar.
These checks do not produce an independent audit receipt.
