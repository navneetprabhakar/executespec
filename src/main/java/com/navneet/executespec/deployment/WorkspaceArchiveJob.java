package com.navneet.executespec.deployment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;

import com.navneet.executespec.config.AgentProperties;
import com.navneet.executespec.state.StateStore;
import com.navneet.executespec.state.entity.PipelineRun;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;

/**
 * Hourly job that archives completed run workspaces to GCS and deletes local copies.
 *
 * <p><b>Strategy:</b>
 *
 * <ol>
 *   <li>Find runs in a terminal state whose {@code completedAt} is older than {@code
 *       archiveAfterHours} (default 24 h) and that have not yet been archived.
 *   <li>For each run: build a zip (reuses {@link WorkspaceExportService}), upload it to GCS,
 *       persist the GCS key + timestamp in the DB, then delete the local workspace directory.
 * </ol>
 *
 * <p>Runs within the first 24 hours are never touched — users can browse and download their code
 * immediately after completion without any latency penalty.
 *
 * <p>After archiving, the download endpoint issues a signed-URL redirect so the client downloads
 * directly from GCS (zero server bandwidth in the data path).
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class WorkspaceArchiveJob {

  private final DeploymentProperties props;
  private final AgentProperties agentProps;
  private final StateStore stateStore;
  private final WorkspaceExportService exportService;
  private final GcsWorkspaceStore gcsStore;
  private final WorkspaceDeletionGuard deletionGuard;

  /**
   * Runs every hour at the top of the hour. ShedLock prevents duplicate execution across MIG
   * instances.
   */
  @Scheduled(cron = "0 0 * * * *")
  @SchedulerLock(name = "WorkspaceArchiveJob", lockAtMostFor = "50m", lockAtLeastFor = "5m")
  public void archiveOldWorkspaces() {
    if (!props.workspace().gcsEnabled()) {
      log.debug("[WorkspaceArchiveJob] GCS disabled — skipping archival");
      return;
    }
    String bucket = props.workspace().gcsBucket();
    if (bucket == null || bucket.isBlank()) {
      log.debug("[WorkspaceArchiveJob] GCS bucket not configured — skipping archival");
      return;
    }

    int archiveAfterHours = props.workspace().archiveAfterHours();
    Instant cutoff = Instant.now().minus(archiveAfterHours, ChronoUnit.HOURS);

    List<PipelineRun> candidates = stateStore.findRunsToCleanup(cutoff);
    if (candidates.isEmpty()) {
      log.debug("[WorkspaceArchiveJob] No workspaces to archive/cleanup");
      return;
    }

    log.info(
        "[WorkspaceArchiveJob] Processing {} workspace(s) for archive/cleanup (completed before"
            + " {})",
        candidates.size(),
        cutoff);

    int archived = 0;
    int failed = 0;

    for (PipelineRun run : candidates) {
      try {
        archiveRun(run.getRunId());
        archived++;
      } catch (Exception e) {
        failed++;
        log.error(
            "[WorkspaceArchiveJob] Failed to archive run {}: {}",
            run.getRunId(),
            e.getMessage(),
            e);
        // Continue — one failure must not block remaining runs
      }
    }

    log.info("[WorkspaceArchiveJob] Done — archived={}, failed={}", archived, failed);
  }

  private void archiveRun(String runId) throws IOException {
    PipelineRun run = stateStore.findRun(runId).orElse(null);
    if (run == null || run.isLocalExecutionRequested()) return;

    if (run.getGcsWorkspaceKey() != null) {
      // Already uploaded to GCS by WorkspaceGcsUploadListener — clean up local ONLY once the remote
      // object is proven to still be there.
      requireRemoteArchive(runId, run.getGcsWorkspaceKey());
      stateStore.markGcsArchived(runId, run.getGcsWorkspaceKey());
      if (!deletionGuard.deleteIfSafe(runId, false, () -> deleteLocalWorkspace(runId))) return;
      log.info(
          "[WorkspaceArchiveJob] Cleaned up local workspace for already-uploaded run {}", runId);
      return;
    }

    // Legacy path: upload + delete
    log.info("[WorkspaceArchiveJob] Archiving run {}", runId);

    Path zipPath = exportService.exportWorkspace(runId);
    try {
      String gcsKey = gcsStore.uploadZip(runId, zipPath);
      // RR-163 — uploadZip returns null when the Storage client was disabled at startup (ADC or
      // bucket probing failed). That is a SKIPPED upload, not a successful one; persisting a null
      // key and deleting the only copy of customer code destroys it permanently.
      requireRemoteArchive(runId, gcsKey);
      stateStore.markGcsArchived(runId, gcsKey);
      if (!deletionGuard.deleteIfSafe(runId, false, () -> deleteLocalWorkspace(runId))) return;

      log.info(
          "[WorkspaceArchiveJob] Archived run {} → gs://{}/{}",
          runId,
          props.workspace().gcsBucket(),
          gcsKey);

    } finally {
      try {
        Files.deleteIfExists(zipPath);
      } catch (IOException ex) {
        log.warn(
            "[WorkspaceArchiveJob] Could not delete temp zip {}: {}", zipPath, ex.getMessage());
      }
    }
  }

  /**
   * Fail-closed proof that a durable remote archive exists before any local deletion (RR-163).
   *
   * <p>A blank key means the upload was skipped or never produced an object. A key that does not
   * resolve to a live GCS object means the archive is not there — {@link
   * GcsWorkspaceStore#exists(String)} itself fails closed on an unavailable client or a storage
   * error, so an unreachable bucket is treated as "no archive", never as "assume it worked".
   *
   * @throws IOException so the caller counts the run as failed and retries on the next pass,
   *     leaving the local workspace intact
   */
  private void requireRemoteArchive(String runId, String gcsKey) throws IOException {
    if (gcsKey == null || gcsKey.isBlank()) {
      throw new IOException(
          "Refusing to delete local workspace for run "
              + runId
              + ": GCS upload produced no object key (storage unavailable or skipped)");
    }
    if (!gcsStore.exists(gcsKey)) {
      throw new IOException(
          "Refusing to delete local workspace for run "
              + runId
              + ": archive object is not present in GCS ("
              + gcsKey
              + ")");
    }
  }

  /**
   * Recursively deletes the local workspace directory for a run. Uses depth-first deletion (deepest
   * files first) so parent directories are empty by the time we try to remove them.
   */
  private boolean deleteLocalWorkspace(String runId) {
    Path workspace = Path.of(agentProps.getWorkspace(), runId).toAbsolutePath().normalize();
    if (!Files.exists(workspace)) {
      log.debug("[WorkspaceArchiveJob] Local workspace already absent for {}", runId);
      return true;
    }
    try (var stream = Files.walk(workspace)) {
      stream
          .sorted(Comparator.reverseOrder())
          .map(Path::toFile)
          .forEach(
              f -> {
                if (!f.delete()) {
                  log.warn("[WorkspaceArchiveJob] Could not delete: {}", f);
                }
              });
      return Files.notExists(workspace);
    } catch (IOException e) {
      log.warn("[WorkspaceArchiveJob] Partial deletion for run {}: {}", runId, e.getMessage());
      return false;
    }
  }
}
