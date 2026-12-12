# Worker conversation snapshots

`ContextStore` remains a best-effort Redis/disk history cache. `ContextSnapshotCodec` encodes
messages explicitly and includes a nullable `SavedContext.workspaceGenerationAttemptId`.

Generic legacy/PATCH reads keep their existing run/task/TTL identity contract. BUILD smoke retries
must use `loadForWorkspaceAttempt`, which additionally requires the exact current physical attempt
id from the live generation capability. Missing historical ids and snapshots from replaced attempts
are rejected even when run/task/time match. BUILD crash recovery starts a fresh transcript after
restoring the accepted generation; it never replays uncommitted candidate claims.

The snapshot's durable id is evidence, not authority. Provider/tool dispatch still requires the
separate live workspace/LLM capability and database lease checks.

## Artifact persistence boundary (2026-12-11)

`WorkspaceArtifactStore` owns bounded no-follow reads and exclusive, unique temporary files with
atomic replacement. Worker snapshots, run journals, and evidence bundles use it; context-document
and diagnostic replacements do too. Unsupported atomic moves preserve the prior artifact and
surface failure through each caller's existing best-effort policy. Scanner source reads are bounded;
remaining direct append/create operations recheck containment and refuse leaf symlinks.

This is a static filesystem admission boundary. It does not prove immunity to concurrent ancestor
replacement, supply workspace-generation authority, serialize competing writers, or fix historical
context-patch semantics. Context-agent activation remains unchanged.
