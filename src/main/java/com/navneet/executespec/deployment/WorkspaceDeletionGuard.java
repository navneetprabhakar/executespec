package com.navneet.executespec.deployment;

import java.util.function.BooleanSupplier;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

/** Serializes both local deletion paths against run updates and workspace authority acquisition. */
@Component
@RequiredArgsConstructor
public class WorkspaceDeletionGuard {
  private final WorkspaceLockService locks;
  private final JdbcTemplate jdbc;
  private final GcsWorkspaceStore archives;

  @Transactional
  public boolean deleteIfSafe(String runId, boolean orphan, BooleanSupplier delete) {
    var lock = locks.getLock(runId);
    if (!lock.tryLock()) return false;
    try {
      // The parent lock blocks new authority FK inserts. Existing leases must be gone,
      // including expired rows whose owner may still be reconciling.
      var rows =
          jdbc.queryForList(
              """
SELECT gcs_workspace_key,
  status IN ('COMPLETE','FAILED','CANCELLED','ABORTED','PARTIAL')
  AND NOT local_execution_requested
  AND completed_at IS NOT NULL AND gcs_archived_at IS NOT NULL
  AND (deleted_at IS NULL OR deleted_at < now()-interval '30 days')
  AND (archived_at IS NULL OR archived_at < now()-interval '30 days')
  AND (run_mode <> 'BUILD' OR coalesce(build_protocol_version,'LEGACY_UNKNOWN') <> 'LEGACY_UNKNOWN')
  AND coalesce(accepted_checkpoint_kind,'') <> 'LOCAL_ARCHIVE' AS eligible
FROM pipeline_run WHERE run_id=? FOR UPDATE
""",
              runId);
      if (orphan) return rows.isEmpty() && delete.getAsBoolean();
      if (rows.isEmpty() || !Boolean.TRUE.equals(rows.getFirst().get("eligible"))) return false;
      String key = (String) rows.getFirst().get("gcs_workspace_key");
      if (key == null || key.isBlank()) return false;
      boolean held =
          Boolean.TRUE.equals(
              jdbc.queryForObject(
                  """
                  SELECT EXISTS(SELECT FROM run_workspace_authority WHERE run_id=?)
                      OR EXISTS(SELECT FROM workspace_generation_attempt WHERE run_id=?
                                AND state NOT IN ('ACCEPTED','ROLLED_BACK'))
                  """,
                  Boolean.class,
                  runId,
                  runId));
      return !held && archives.exists(key) && delete.getAsBoolean();
    } finally {
      lock.unlock();
    }
  }
}
