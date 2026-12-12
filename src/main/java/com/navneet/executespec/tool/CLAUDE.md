# Tool execution and evidence boundaries

Use the canonical capability table for aliases. DIAGNOSTICS executes project-controlled commands
and is mutating, not a parallel/read-only capability. Required sandbox routing must never fall back
to host execution when runtime readiness fails.

Optional post-edit Python diagnostics use isolated interpreter flags (`-I -S -B`) and the bounded
process runner. They skip unsupported host diagnostics when sandbox isolation is required. The
feature remains default-disabled; lack of optional diagnostics does not turn a successful edit into
a failure. Tool-output spills validate the tool label, check workspace ancestor containment and
create a new no-follow leaf. These lexical/filesystem checks are not an OS isolation claim.

Absolute shell arguments are normalized before directory-segment checks. Fixed device entries
require exact names, and a configured filesystem root does not authorize arbitrary host paths.
These checks remain textual defense in depth, not filesystem isolation or a substitute for the
required sandbox routing gate.

RunTestsEnvelope uses parsed positive test counts for every framework. Exit zero alone, all-skipped
output or missing counts adds an errored refusal signal. Aggregate counts do not certify requested
selector identities; unreported_requested_ids retains those selectors. This preserves the existing
envelope and worker completion gate while keeping final generation acceptance independent.

## Remote completion

Local-hands settlement persists the completion before releasing a live waiter. If the write
outcome is uncertain, reconcile by run and call identity. Retry unresolved delivery. The
sessionless benchmark transport remains transient.


GitTool resolves each branch-based push to a fixed object before dispatch. The publication guard
reads that commit and the refspec uses the same object. Keep the explicit expected remote lease
for cloned feature branches and fast-forward semantics on existing PR branches.
