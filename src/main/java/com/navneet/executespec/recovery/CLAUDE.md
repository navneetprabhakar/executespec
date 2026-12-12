# Startup recovery

Failure from a scanner snapshot uses `PipelineRunRepository.failRecoveryCandidate`: status,
execution owner, heartbeat and resume-attempt count must still match. It writes only terminal
fields and emits terminal SSE only after winning the conditional update. Never save the full
scanner entity or increment its detached recovery count after dispatch failure. A newer heartbeat,
new owner, cancellation or terminal transition supersedes the snapshot.

`PipelineRunRecoveryQueries` groups the inherited Spring Data recovery compare-and-set operations;
`PipelineRunRepository` remains the injectable repository and its caller-facing methods are unchanged.
