package com.navneet.executespec.deployment;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import com.navneet.executespec.config.AgentProperties;
import com.navneet.executespec.state.StateStore;
import com.navneet.executespec.state.entity.PipelineRun;
import com.navneet.executespec.testgen.BoundedProcess;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Ensures a run's workspace is available on the local filesystem.
 *
 * <p><b>Fast path:</b> returns an existing workspace under the same lock used by restoration.
 *
 * <p><b>Restore path:</b> if the workspace was archived to GCS (after a VM restart or normal
 * archival), downloads the zip, extracts it, and re-initialises a git repository so downstream
 * consumers (apply-suggestion, preview, chat, code viewer) can operate as normal.
 *
 * <p>Thread-safe: concurrent requests for the same runId block until the first download completes
 * (bounded stable lock stripes). Restores publish only after staging and Git initialization.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WorkspaceRestoreService {

  private final AgentProperties agentProps;
  private final StateStore stateStore;
  private final GcsWorkspaceStore gcsStore;

  /** Per-runId lock to prevent concurrent downloads of the same workspace. */
  // Stable bounded stripes: removing a per-run monitor while waiters exist splits ownership.
  private final Object[] restoreLocks =
      java.util.stream.IntStream.range(0, 256).mapToObj(ignored -> new Object()).toArray();

  /**
   * RR-161 zip-bomb ceilings. A restored workspace is a real repository, so these are generous, but
   * a crafted archive must not be able to exhaust host disk/inodes or the heap during extraction.
   */
  private static final long MAX_TOTAL_UNCOMPRESSED_BYTES = 8L * 1024 * 1024 * 1024; // 8 GiB

  private static final long MAX_ENTRY_BYTES = 2L * 1024 * 1024 * 1024; // 2 GiB

  private static final int MAX_ENTRIES = 200_000;

  /**
   * Returns the local workspace path for the given run, restoring from GCS if necessary.
   *
   * @param runId the pipeline run ID
   * @return absolute path to the workspace directory
   * @throws WorkspaceArchiveUnavailableException if no durable archive exists for the run
   */
  public Path ensureWorkspaceAvailable(String runId) {
    if (runId == null || !runId.matches("[A-Za-z0-9_-][A-Za-z0-9_.-]{0,127}")) {
      throw new IllegalArgumentException("Invalid workspace run identity");
    }
    Path root = Path.of(agentProps.getWorkspace()).toAbsolutePath().normalize();
    Path workspace = root.resolve(runId);
    Object lock = restoreLocks[Math.floorMod(runId.hashCode(), restoreLocks.length)];
    synchronized (lock) {
      try {
        Files.createDirectories(root);
        com.navneet.executespec.security.SafeWorkspacePath.requireWithin(root, workspace);
        // A restore never exposes this directory until extraction and Git reconstruction finish.
        if (Files.isDirectory(workspace, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return workspace;
        PipelineRun run = stateStore.findRun(runId).orElse(null);
        if (run == null || run.getGcsWorkspaceKey() == null) {
          throw new WorkspaceArchiveUnavailableException(runId);
        }
        restoreFromGcs(runId, run.getGcsWorkspaceKey(), workspace);
        return workspace;
      } catch (IOException failure) {
        throw new IllegalStateException("Workspace restoration failed for run " + runId, failure);
      }
    }
  }

  private void restoreFromGcs(String runId, String gcsKey, Path workspace) throws IOException {
    Path staging = Files.createTempDirectory(workspace.getParent(), ".restore-");
    try {
      Path zipPath = gcsStore.downloadToTemp(gcsKey, runId);
      try {
        extractZip(zipPath, staging);
        initGitRepo(staging);
        // Same-filesystem atomic rename publishes only the complete workspace. Unsupported atomic
        // moves refuse restoration; never fall back to exposing a partially copied directory.
        Files.move(staging, workspace, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        log.info(
            "[WorkspaceRestore] Restored workspace for run {} ({} files)",
            runId,
            countFiles(workspace));
      } finally {
        Files.deleteIfExists(zipPath);
      }
    } finally {
      deleteDir(staging);
    }
  }

  private void extractZip(Path zipPath, Path targetDir) throws IOException {
    // RR-161: the previous extraction had a zip-slip guard but no size, count, or per-entry caps,
    // so a crafted archive (few compressed bytes, terabytes expanded, or millions of entries) could
    // exhaust host disk/inodes. Bound entry count, per-entry bytes and total uncompressed bytes,
    // and copy through a bounded loop rather than the unbounded Files.copy(zis, ...).
    long totalBytes = 0;
    int entryCount = 0;
    byte[] buffer = new byte[8192];
    try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(zipPath))) {
      ZipEntry entry;
      while ((entry = zis.getNextEntry()) != null) {
        if (++entryCount > MAX_ENTRIES) {
          throw new IOException(
              "Archive rejected: exceeds " + MAX_ENTRIES + " entries (possible zip bomb)");
        }
        Path entryPath = targetDir.resolve(entry.getName()).normalize();
        // Security: prevent zip-slip attack
        if (!entryPath.startsWith(targetDir)) {
          throw new IOException("Zip entry escapes target directory: " + entry.getName());
        }
        for (Path segment : targetDir.relativize(entryPath)) {
          if (".git".equalsIgnoreCase(segment.toString()))
            throw new IOException("Archive contains Git control metadata");
        }
        if (entry.isDirectory()) {
          if (zis.read() != -1) throw new IOException("Archive directory has a nonempty body");
          Files.createDirectories(entryPath);
          zis.closeEntry();
          continue;
        }
        Files.createDirectories(entryPath.getParent());
        long entryBytes = 0;
        try (OutputStream out =
            Files.newOutputStream(
                entryPath,
                java.nio.file.StandardOpenOption.CREATE_NEW,
                java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
          int n;
          while ((n = zis.read(buffer)) != -1) {
            entryBytes += n;
            totalBytes += n;
            if (entryBytes > MAX_ENTRY_BYTES) {
              throw new IOException(
                  "Archive rejected: entry " + entry.getName() + " exceeds per-file cap");
            }
            if (totalBytes > MAX_TOTAL_UNCOMPRESSED_BYTES) {
              throw new IOException(
                  "Archive rejected: uncompressed size exceeds cap (possible zip bomb)");
            }
            out.write(buffer, 0, n);
          }
        }
        zis.closeEntry();
      }
    }
  }

  /**
   * Re-initialises a git repository in the restored workspace. The archived zip excludes .git, so
   * we create a fresh repo with all files committed. This is required for apply-suggestion (which
   * creates branches off main).
   *
   * <p>RR-162: git reconstruction failure is FATAL, not swallowed. Apply, diff, sync and
   * publication paths assume a valid git repository; the prior code caught every git error as
   * "non-fatal" while {@code restoreFromGcs} still returned the directory as restored, so those
   * consumers received a workspace that violated their invariants (partial commits, false diffs, or
   * publication of unproven archive contents). A failure now propagates so the caller cleans up the
   * partial extraction and returns a typed failure rather than a corrupt success.
   */
  private void initGitRepo(Path workspace) throws IOException {
    runGit(workspace, "git", "init", "-b", "main");
    runGit(workspace, "git", "config", "user.email", "agent@executespec.local");
    runGit(workspace, "git", "config", "user.name", "ExecuteSpec Agent");
    runGit(workspace, "git", "add", "-A");
    runGit(workspace, "git", "commit", "--allow-empty", "-m", "restored from GCS archive");
  }

  private void runGit(Path dir, String... cmd) throws IOException {
    var argv = new java.util.ArrayList<String>(java.util.List.of(cmd));
    argv.add(1, "-c");
    argv.add(2, "core.hooksPath=/dev/null");
    ProcessBuilder pb = new ProcessBuilder(argv).directory(dir.toFile()).redirectErrorStream(true);
    // Same read-before-waitFor pattern as the RR-651/RR-999 family: the old drain read stdout to
    // EOF and then called waitFor() with NO timeout, so a hung git could block restore forever.
    // BoundedProcess drains on a separate thread with a reachable deadline and a bounded buffer.
    BoundedProcess.Outcome outcome;
    try {
      outcome = BoundedProcess.run(pb, Duration.ofSeconds(60));
    } catch (IOException e) {
      throw e;
    } catch (Exception e) {
      throw new IOException("Command failed: " + String.join(" ", cmd), e);
    }
    if (!outcome.finished()) {
      throw new IOException("Command timed out: " + String.join(" ", cmd));
    }
    if (outcome.exitCode() != 0) {
      throw new IOException(
          "Command failed (exit " + outcome.exitCode() + "): " + String.join(" ", cmd));
    }
  }

  private long countFiles(Path dir) {
    try (var stream = Files.walk(dir)) {
      return stream.filter(Files::isRegularFile).count();
    } catch (IOException e) {
      return -1;
    }
  }

  private void deleteDir(Path dir) {
    if (!Files.exists(dir)) return;
    try (var stream = Files.walk(dir)) {
      stream
          .sorted(Comparator.reverseOrder())
          .map(Path::toFile)
          .forEach(
              f -> {
                if (!f.delete()) {
                  log.warn("[WorkspaceRestore] Could not delete: {}", f);
                }
              });
    } catch (IOException e) {
      log.warn("[WorkspaceRestore] Partial cleanup for {}: {}", dir, e.getMessage());
    }
  }
}
