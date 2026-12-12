package com.navneet.executespec.deployment.preview.engine;

import java.time.Duration;
import java.util.List;

import com.navneet.executespec.deployment.preview.PreviewProperties;
import com.navneet.executespec.testgen.BoundedProcess;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Keeps the main app's local BuildKit layer cache bounded.
 *
 * <p>Every 6 h (configurable), runs {@code docker builder prune --keep-storage 10g} to evict the
 * least-recently-used layers when the cache exceeds 10 GB. Also prunes preview-engine-labelled
 * local images older than 24 h so stale tags don't linger on builder VMs.
 *
 * <p>No-op when {@code preview.engine.route-via=false} (we aren't building preview-engine-bound
 * images, so no cache to manage).
 */
@Component
public class BuildCachePruneJob {

  private static final Logger log = LoggerFactory.getLogger(BuildCachePruneJob.class);

  private final PreviewProperties props;
  private final String keepStorage;
  private final String imageUntil;

  public BuildCachePruneJob(
      PreviewProperties props,
      @Value("${preview.engine.build-cache.keep-storage:10g}") String keepStorage,
      @Value("${preview.engine.build-cache.image-until:24h}") String imageUntil) {
    this.props = props;
    this.keepStorage = keepStorage;
    this.imageUntil = imageUntil;
  }

  /** Runs every 6 h — see {@code preview.engine.build-cache.cron-millis}. */
  @Scheduled(
      fixedDelayString = "${preview.engine.build-cache.cron-millis:21600000}",
      initialDelay = 30 * 60_000)
  public void prune() {
    if (!props.getEngine().isRouteVia()) return;

    String cacheOut =
        exec(List.of("docker", "builder", "prune", "-f", "--keep-storage", keepStorage));
    if (cacheOut != null && cacheOut.contains("Total:")) {
      log.info(
          "buildkit cache prune (keep-storage={}): {}",
          keepStorage,
          cacheOut.replaceAll("\\s+", " ").trim());
    }

    if (Thread.currentThread().isInterrupted()) return;
    String imgOut =
        exec(
            List.of(
                "docker",
                "image",
                "prune",
                "-f",
                "--filter",
                "label=executespec.preview-run=true",
                "--filter",
                "until=" + imageUntil));
    if (imgOut != null && imgOut.contains("Total reclaimed space:") && !imgOut.contains("0B")) {
      log.info(
          "preview-run image prune (until={}): {}",
          imageUntil,
          imgOut.replaceAll("\\s+", " ").trim());
    }
  }

  private String exec(List<String> cmd) {
    try {
      ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
      var result = BoundedProcess.runTail(pb, Duration.ofSeconds(120), 8000);
      if (!result.finished() || result.exitCode() != 0) {
        log.warn("Build cache command failed or timed out (exit={})", result.exitCode());
        return null;
      }
      return result.output();
    } catch (Exception e) {
      log.warn("build-cache prune failed: {}", e.getMessage());
      return null;
    }
  }
}
