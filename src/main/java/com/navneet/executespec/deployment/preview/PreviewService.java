package com.navneet.executespec.deployment.preview;

import static com.navneet.executespec.config.CustomMetricsConfig.*;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

import jakarta.annotation.PreDestroy;

import com.navneet.executespec.auth.entity.AppUser;
import com.navneet.executespec.auth.entity.TierConfig;
import com.navneet.executespec.auth.repository.TierConfigRepository;
import com.navneet.executespec.config.AgentProperties;
import com.navneet.executespec.deployment.ArtifactRegistryClient;
import com.navneet.executespec.deployment.CloudRunClient;
import com.navneet.executespec.deployment.WorkspaceRestoreService;
import com.navneet.executespec.deployment.preview.vm.PreviewDeploymentService;
import com.navneet.executespec.deployment.preview.vm.PreviewVmResult;
import com.navneet.executespec.sse.RunEvent;
import com.navneet.executespec.sse.SseBroadcaster;
import com.navneet.executespec.state.StateStore;
import com.navneet.executespec.state.entity.PipelineRun;
import com.navneet.executespec.testgen.BoundedProcess;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import io.micrometer.context.ContextSnapshotFactory;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;

/**
 * Preview service — builds and runs ephemeral dev servers in one of two modes:
 *
 * <ul>
 *   <li><b>docker</b> (default): Docker Compose on local machine, Caddy reverse proxy for HTTPS.
 *       TTL: 5 minutes.
 *   <li><b>cloud-run</b>: Build image → push to Artifact Registry → deploy to GCP Cloud Run. Cloud
 *       Run provides managed HTTPS with public URLs, no proxy needed. TTL: 5 minutes.
 * </ul>
 *
 * <p>Mode is configured via {@code preview.mode} property (default: "docker").
 *
 * <p>Lifecycle: IDLE → ANALYZING → BUILDING → STARTING → RUNNING → STOPPED/FAILED/TIMED_OUT. Each
 * preview auto-expires after the configured TTL.
 *
 * <p><b>Reliability:</b> All subprocess commands have timeouts. Virtual threads use {@link
 * io.micrometer.context.ContextSnapshotFactory} for trace propagation. The {@code ACTIVE_PREVIEWS}
 * gauge is decremented on all terminal states. Cloud Run resources (service + AR image) are cleaned
 * up on failure. Logs are available for both Docker Compose and Cloud Run modes.
 */
@Service
@Slf4j
public class PreviewService {

  private final DevDockerfileGenerator dockerfileGen;
  private final DatabaseDetector databaseDetector;
  private final EnvVarDetector envVarDetector;
  private final ComposeFileGenerator composeFileGen;
  private final ComposeExecutor composeExecutor;
  private final PreviewPortPool portPool;
  private final PreviewProperties props;
  private final SseBroadcaster broadcaster;
  private final StateStore stateStore;
  private final AgentProperties agentProps;
  private final TierConfigRepository tierConfigRepo;
  private final WorkspaceRestoreService restoreService;
  private final MeterRegistry meterRegistry;
  private final GlobalPreviewLimiter globalPreviewLimiter;

  /**
   * Optional — when {@code preview.engine.route-via=true}, dispatches the "build → push → hand off
   * to preview-engine" flow instead of the legacy docker-compose path. Bean only present when
   * preview-engine classes are on the classpath (always true in this repo after integration lands).
   */
  private final ObjectProvider<CaddyProxyManager> caddyProxyProvider;

  private final ObjectProvider<ArtifactRegistryClient> artifactRegistryClientProvider;
  private final ObjectProvider<CloudRunClient> cloudRunClientProvider;
  private final ObjectProvider<com.navneet.executespec.testgen.TestPreviewCoordinator>
      testPreviewCoordinatorProvider;
  private final ObjectProvider<PreviewDeploymentService> vmPreviewServiceProvider;
  private final ObjectProvider<
          com.navneet.executespec.deployment.preview.engine.PreviewEngineHandoff>
      engineHandoffProvider;
  private final PreviewWorkspaceResolver workspaceResolver;

  /** runId → preview-engine preview id, set when we hand off through the engine. */
  private final ConcurrentHashMap<String, String> enginePreviewIds = new ConcurrentHashMap<>();

  /** runId → session */
  private final ConcurrentHashMap<String, PreviewSession> active = new ConcurrentHashMap<>();

  /** runId → last-used env vars (preserved across rebuild so users don't re-enter secrets) */
  private final ConcurrentHashMap<String, java.util.UUID> inFlightBuilds =
      new ConcurrentHashMap<>();

  private final ConcurrentHashMap<String, Path> stagedContexts = new ConcurrentHashMap<>();

  private final ConcurrentHashMap<String, Map<String, String>> lastEnvVars =
      new ConcurrentHashMap<>();

  private final Set<String> stopping = ConcurrentHashMap.newKeySet();

  private record Reservation(java.util.UUID id, String userId) {}

  private final Map<String, Reservation> reservations = new ConcurrentHashMap<>();

  private record QueuedPreview(String runId, java.util.UUID id, Runnable dispatch) {}

  private final ConcurrentLinkedQueue<QueuedPreview> previewQueue = new ConcurrentLinkedQueue<>();

  private static final Set<String> COMPLETE_STATUSES = Set.of("COMPLETE", "PARTIAL");
  private static final Set<String> PREVIEW_ALLOWED_STATUSES =
      Set.of("COMPLETE", "PARTIAL", "WORKING", "REVIEWING", "AWAITING_MERGE");
  private static final String COMPOSE_PREFIX = "es-preview-";
  private static final int HEALTH_CHECK_RETRIES = 30;
  private static final int HEALTH_CHECK_INTERVAL_MS = 2000;

  private final HttpClient httpClient =
      HttpClient.newBuilder()
          .connectTimeout(Duration.ofSeconds(5))
          .followRedirects(HttpClient.Redirect.NORMAL)
          .version(
              HttpClient.Version
                  .HTTP_1_1) // Force HTTP/1.1 — dev servers (Vite, Flask) may not support HTTP/2
          .build();

  @Autowired
  public PreviewService(
      DevDockerfileGenerator dockerfileGen,
      DatabaseDetector databaseDetector,
      EnvVarDetector envVarDetector,
      ComposeFileGenerator composeFileGen,
      ComposeExecutor composeExecutor,
      PreviewPortPool portPool,
      PreviewProperties props,
      SseBroadcaster broadcaster,
      StateStore stateStore,
      AgentProperties agentProps,
      TierConfigRepository tierConfigRepo,
      WorkspaceRestoreService restoreService,
      MeterRegistry meterRegistry,
      GlobalPreviewLimiter globalPreviewLimiter,
      ObjectProvider<CaddyProxyManager> caddyProxyProvider,
      ObjectProvider<ArtifactRegistryClient> artifactRegistryClientProvider,
      ObjectProvider<CloudRunClient> cloudRunClientProvider,
      ObjectProvider<com.navneet.executespec.testgen.TestPreviewCoordinator>
          testPreviewCoordinatorProvider,
      ObjectProvider<PreviewDeploymentService> vmPreviewServiceProvider,
      ObjectProvider<com.navneet.executespec.deployment.preview.engine.PreviewEngineHandoff>
          engineHandoffProvider,
      PreviewWorkspaceResolver workspaceResolver) {
    this.dockerfileGen = dockerfileGen;
    this.databaseDetector = databaseDetector;
    this.envVarDetector = envVarDetector;
    this.composeFileGen = composeFileGen;
    this.composeExecutor = composeExecutor;
    this.portPool = portPool;
    this.props = props;
    this.broadcaster = broadcaster;
    this.stateStore = stateStore;
    this.agentProps = agentProps;
    this.tierConfigRepo = tierConfigRepo;
    this.restoreService = restoreService;
    this.meterRegistry = meterRegistry;
    this.globalPreviewLimiter = globalPreviewLimiter;
    this.caddyProxyProvider = caddyProxyProvider;
    this.artifactRegistryClientProvider = artifactRegistryClientProvider;
    this.cloudRunClientProvider = cloudRunClientProvider;
    this.testPreviewCoordinatorProvider = testPreviewCoordinatorProvider;
    this.vmPreviewServiceProvider = vmPreviewServiceProvider;
    this.engineHandoffProvider = engineHandoffProvider;
    this.workspaceResolver = workspaceResolver;
  }

  PreviewService(
      DevDockerfileGenerator dockerfileGen,
      DatabaseDetector databaseDetector,
      EnvVarDetector envVarDetector,
      ComposeFileGenerator composeFileGen,
      ComposeExecutor composeExecutor,
      PreviewPortPool portPool,
      PreviewProperties props,
      SseBroadcaster broadcaster,
      StateStore stateStore,
      AgentProperties agentProps,
      TierConfigRepository tierConfigRepo,
      WorkspaceRestoreService restoreService,
      MeterRegistry meterRegistry,
      GlobalPreviewLimiter globalPreviewLimiter) {
    this(
        dockerfileGen,
        databaseDetector,
        envVarDetector,
        composeFileGen,
        composeExecutor,
        portPool,
        props,
        broadcaster,
        stateStore,
        agentProps,
        tierConfigRepo,
        restoreService,
        meterRegistry,
        globalPreviewLimiter,
        emptyProvider(),
        emptyProvider(),
        emptyProvider(),
        emptyProvider(),
        emptyProvider(),
        emptyProvider(),
        null);
  }

  private static <T> ObjectProvider<T> emptyProvider() {
    return new ObjectProvider<>() {
      @Override
      public T getObject(Object... args) {
        return null;
      }

      @Override
      public T getIfAvailable() {
        return null;
      }

      @Override
      public T getIfUnique() {
        return null;
      }

      @Override
      public T getObject() {
        return null;
      }
    };
  }

  private CaddyProxyManager caddyProxy() {
    return caddyProxyProvider.getIfAvailable();
  }

  private ArtifactRegistryClient artifactRegistryClient() {
    return artifactRegistryClientProvider.getIfAvailable();
  }

  private CloudRunClient cloudRunClient() {
    return cloudRunClientProvider.getIfAvailable();
  }

  private com.navneet.executespec.testgen.TestPreviewCoordinator testPreviewCoordinator() {
    return testPreviewCoordinatorProvider.getIfAvailable();
  }

  private PreviewDeploymentService vmPreviewService() {
    return vmPreviewServiceProvider.getIfAvailable();
  }

  private com.navneet.executespec.deployment.preview.engine.PreviewEngineHandoff engineHandoff() {
    return engineHandoffProvider.getIfAvailable();
  }

  private Path resolvePreviewWorkspace(String runId) {
    Path restoredRunRoot = restoreService.ensureWorkspaceAvailable(runId);
    // The package-private compatibility constructor is used only by focused legacy tests. The
    // production @Autowired constructor requires this resolver as a normal bean so a wiring error
    // cannot silently reintroduce the run-root build-context bug.
    return workspaceResolver == null
        ? restoredRunRoot
        : workspaceResolver.resolve(runId, restoredRunRoot);
  }

  /** Analyze workspace for database and env var requirements (pre-start step). */
  public PreviewAnalysis analyze(String runId) {
    Path workspace = resolvePreviewWorkspace(runId);
    DatabaseType dbType = databaseDetector.detect(workspace);
    List<EnvVarDetector.DetectedEnvVar> envVars = envVarDetector.detect(workspace);

    // Filter out DATABASE category vars — they're auto-injected by ComposeFileGenerator
    List<EnvVarDetector.DetectedEnvVar> userVars =
        envVars.stream()
            .filter(v -> v.category() != EnvVarDetector.EnvVarCategory.DATABASE)
            .toList();

    return new PreviewAnalysis(dbType, userVars);
  }

  /**
   * Start a preview for a completed run. Returns immediately with ANALYZING status. The actual
   * build + start happens on a virtual thread via Docker Compose.
   *
   * @param envVars user-provided environment variables (may be null/empty)
   */
  public PreviewSession start(String runId, AppUser user, Map<String, String> envVars) {
    // Guard: preview enabled
    if (!props.isEnabled()) {
      throw new PreviewException("Preview is disabled");
    }

    // Guard: run must exist and be complete
    PipelineRun run =
        stateStore
            .findRun(runId)
            .orElseThrow(() -> new PreviewException("Run not found: " + runId));
    if (!PREVIEW_ALLOWED_STATUSES.contains(run.getStatus())) {
      throw new PreviewException(
          "Run must be complete to preview (current status: " + run.getStatus() + ")");
    }

    // SECURITY: synchronized block ensures atomic check-count-insert to prevent
    // race condition where two concurrent requests both pass the limit check.
    final java.util.UUID buildId = java.util.UUID.randomUUID();
    Map<String, String> safeEnvVars = envVars == null ? Map.of() : Map.copyOf(envVars);
    PreviewSession session;
    PreviewProjectType type;
    PreviewMode mode;
    Path workspace;
    String sourceGeneration = null;
    String projectName;
    Duration ttl;
    synchronized (active) {
      // Guard: idempotent — return existing session if still active.
      // If FAILED or TIMED_OUT, remove it so the user can retry.
      // If ANALYZING/BUILDING/STARTING/RUNNING, return as-is (no restart).
      if (isCaddyRemovalPending(runId)) throw new PreviewException("Preview route cleanup pending");
      if (stopping.contains(runId)) throw new PreviewException("Preview is stopping");
      PreviewSession existing = active.get(runId);
      if (inFlightBuilds.containsKey(runId)
          && (existing == null
              || existing.status() == PreviewStatus.FAILED
              || existing.status() == PreviewStatus.TIMED_OUT)) {
        throw new PreviewException(
            "The previous preview build is still stopping. Retry when it has finished.");
      }
      if (existing != null) {
        if (existing.status() == PreviewStatus.FAILED
            || existing.status() == PreviewStatus.TIMED_OUT) {
          // Clean up stale failed session so retry starts fresh
          if (isVmMode() && vmPreviewService() != null && existing.composeProjectName() != null) {
            try {
              vmPreviewService().teardown(existing.composeProjectName());
            } catch (Exception ignored) {
              /* best-effort cleanup */
            }
          } else if (existing.cloudRunServiceName() != null) {
            cleanupCloudRun(existing.cloudRunServiceName(), existing.imageUri());
          } else {
            cleanupCompose(existing);
          }
          active.remove(runId);
          discardStagedContext(runId);
          log.info("Cleared failed preview session for run {} — allowing retry", runId);
        } else {
          if (workspaceResolver != null
              && !workspaceResolver.matchesGeneration(
                  restoreService.ensureWorkspaceAvailable(runId), existing.workspaceGeneration())) {
            throw new PreviewException(
                "Preview belongs to an earlier code generation. Restart the preview for the current"
                    + " code.");
          }
          return existing;
        }
      }

      // Guard: concurrent preview limit (in-memory check for single-instance correctness)
      long userPreviewCount =
          reservations.values().stream().filter(r -> r.userId().equals(user.getId())).count();
      int maxConcurrent = getMaxConcurrent(user.getTier());
      if (userPreviewCount >= maxConcurrent) {
        throw new PreviewException(
            "Max concurrent previews reached ("
                + maxConcurrent
                + " for "
                + user.getTier()
                + " tier). Stop an existing preview first.");
      }

      // Guard: Redis-backed global limit (cross-instance enforcement)
      if (!globalPreviewLimiter.tryAcquire(user.getId().toString(), user.getTier())) {
        throw new PreviewException(
            "Max concurrent previews reached for your tier ("
                + user.getTier()
                + "). Stop an existing preview first.");
      }

      // Slot is acquired — anything that throws before `active.put` MUST release it, or the
      // Redis-backed limiter will leak slots forever for this user across instances.
      // Audit: 2026-05-12 line-by-line review item I #56.
      boolean acquired = true;
      try {
        // Guard: per-run preview start limit
        int maxStarts =
            tierConfigRepo.findById(user.getTier()).map(TierConfig::getMaxPreviewStarts).orElse(3);
        if (maxStarts >= 0 && run.getPreviewStartCount() >= maxStarts) {
          throw new PreviewException(
              "Preview limit reached for this run ("
                  + run.getPreviewStartCount()
                  + "/"
                  + maxStarts
                  + "). Upgrade your plan for more.");
        }

        // Increment preview start counter
        run.setPreviewStartCount(run.getPreviewStartCount() + 1);
        stateStore.saveRun(run);

        // Detect project type (restore from GCS if needed)
        if (workspaceResolver == null) {
          workspace = resolvePreviewWorkspace(runId);
        } else {
          var staged =
              workspaceResolver.resolveBound(runId, restoreService.ensureWorkspaceAvailable(runId));
          workspace = staged.workspace();
          stagedContexts.put(runId, workspace);
          sourceGeneration = staged.generation();
        }
        type = dockerfileGen.detect(workspace);
        if (type == null) {
          throw new PreviewException("Unsupported project type — could not detect build system.");
        }

        // Detect preview mode: WEB, CLI_TERMINAL, or MCP_INSPECTOR
        mode = dockerfileGen.detectMode(type, workspace);
        log.info("Preview mode for run {}: {} (type={})", runId, mode, type);

        // Create initial session
        projectName = composeProjectName(runId);
        ttl = Duration.ofMinutes(props.getPreviewTtlMinutes());

        // For Cloud Run mode, store the service name upfront so the orphan cleanup
        // job sees it as active during the build/push/deploy cycle.
        String crServiceName =
            isCloudRunMode()
                ? "es-preview-" + (runId.length() > 8 ? runId.substring(0, 8) : runId)
                : null;

        session =
            new PreviewSession(
                runId,
                projectName,
                type,
                mode,
                null,
                PreviewStatus.ANALYZING,
                null,
                0,
                null,
                Instant.now(),
                Instant.now().plus(ttl),
                crServiceName,
                null);
        session = session.withWorkspaceGeneration(sourceGeneration);
        reservations.put(runId, new Reservation(buildId, user.getId()));
        Metrics.ACTIVE_PREVIEWS.incrementAndGet();
        if (!safeEnvVars.isEmpty()) lastEnvVars.put(runId, safeEnvVars);
        active.put(runId, session);
        inFlightBuilds.put(runId, buildId);
        acquired = false; // active.put now owns the slot — release will happen via stop()
      } finally {
        if (acquired) {
          try {
            globalPreviewLimiter.release(user.getId().toString());
          } catch (Exception releaseEx) {
            log.warn(
                "[Preview] Failed to release limiter slot after failed start for run {}: {}",
                runId,
                releaseEx.getMessage());
          }
        }
      }
    } // end synchronized

    Counter.builder(PREVIEW_STARTS).register(meterRegistry).increment();

    // Capture observation context so virtual threads propagate traceId/spanId
    var snapshot = ContextSnapshotFactory.builder().build().captureAll();
    String shortId = runId.length() > 8 ? runId.substring(0, 8) : runId;
    if (isVmMode()) {
      Runnable dispatch =
          snapshot.wrap(
              () ->
                  runPreviewBuild(
                      runId,
                      buildId,
                      () ->
                          buildAndStartVm(runId, workspace, type, mode, projectName, safeEnvVars)));
      boolean available;
      try {
        available = vmPreviewService() == null || vmPreviewService().hasCapacity();
      } catch (RuntimeException failure) {
        stop(runId);
        discardStagedContext(runId);
        inFlightBuilds.remove(runId, buildId);
        throw failure;
      }
      if (!available) {
        synchronized (active) {
          if (active.get(runId) != session) {
            discardStagedContext(runId);
            inFlightBuilds.remove(runId, buildId);
            throw new PreviewException("Preview stopped before queue admission");
          }
          var queued =
              new PreviewSession(
                      runId,
                      projectName,
                      type,
                      mode,
                      null,
                      PreviewStatus.QUEUED,
                      null,
                      0,
                      "Waiting for a preview slot...",
                      session.startedAt(),
                      session.expiresAt(),
                      null,
                      null)
                  .withWorkspaceGeneration(session.workspaceGeneration());
          active.put(runId, queued);
          previewQueue.add(new QueuedPreview(runId, buildId, dispatch));
          broadcaster.emit(runId, RunEvent.log(runId, null, "Waiting for a preview slot..."));
          return queued;
        }
      }
      Thread.ofVirtual().name("preview-vm-" + shortId).start(dispatch);
    } else if (isCloudRunMode()) {
      Thread.ofVirtual()
          .name("preview-cr-" + shortId)
          .start(
              snapshot.wrap(
                  () ->
                      runPreviewBuild(
                          runId,
                          buildId,
                          () ->
                              buildAndStartCloudRun(
                                  runId, workspace, type, mode, projectName, safeEnvVars))));
    } else if (engineHandoff() != null && props.getEngine().isRouteVia()) {
      // Route via preview-engine: main app builds + pushes, preview-engine runs.
      String tierName = user.getTier() == null ? "LOCAL" : String.valueOf(user.getTier());
      String userId = String.valueOf(user.getId());
      int ttlSeconds = (int) ttl.getSeconds();
      Thread.ofVirtual()
          .name("preview-engine-" + shortId)
          .start(
              snapshot.wrap(
                  () ->
                      runPreviewBuild(
                          runId,
                          buildId,
                          () ->
                              buildAndStartViaEngine(
                                  runId,
                                  workspace,
                                  type,
                                  mode,
                                  projectName,
                                  safeEnvVars,
                                  userId,
                                  tierName,
                                  ttlSeconds))));
    } else {
      Thread.ofVirtual()
          .name("preview-docker-" + shortId)
          .start(
              snapshot.wrap(
                  () ->
                      runPreviewBuild(
                          runId,
                          buildId,
                          () ->
                              buildAndStart(
                                  runId, workspace, type, mode, projectName, safeEnvVars))));
    }

    log.info(
        "Preview started for run {} (type={}, mode={}, project={}, ttl={}min)",
        runId,
        type,
        mode,
        projectName,
        ttl.toMinutes());
    return session;
  }

  /** Backward-compatible start without env vars. */
  public PreviewSession start(String runId, AppUser user) {
    return start(runId, user, null);
  }

  /** Stop a running preview. Tears down Docker Compose or Cloud Run service. Idempotent. */
  public void stop(String runId) {
    stopIfCurrent(runId, null);
  }

  private void stopIfCurrent(String runId, PreviewSession expected) {
    PreviewSession session;
    synchronized (active) {
      if (expected != null && active.get(runId) != expected) return;
      session = active.remove(runId);
      if (session == null) return;
      lastEnvVars.remove(runId);
      previewQueue.removeIf(
          q -> {
            if (!q.runId().equals(runId)) return false;
            inFlightBuilds.remove(runId, q.id());
            return true;
          });
      stopping.add(runId);
    }
    try {
      releaseSlotOnce(runId);
      String mode;
      String enginePreviewId = enginePreviewIds.remove(runId);
      if (session.status() == PreviewStatus.QUEUED
          || (isVmMode() && session.status() != PreviewStatus.RUNNING)) {
        mode = "queued";
      } else if (session.status() != PreviewStatus.RUNNING
          && session.cloudRunServiceName() == null
          && enginePreviewId == null
          && (isCloudRunMode() || (props.getEngine().isRouteVia() && engineHandoff() != null))) {
        mode = "remote-starting";
      } else if (enginePreviewId != null && engineHandoff() != null) {
        // Preview-engine owns the container — ask it to stop.
        try {
          engineHandoff().stop(enginePreviewId);
        } catch (Exception e) {
          log.warn("preview-engine stop for {} failed: {}", runId, e.getMessage());
        }
        mode = "preview-engine";
      } else if (isVmMode() && vmPreviewService() != null && session.composeProjectName() != null) {
        // VM mode: teardown via SSH on the preview VM
        try {
          vmPreviewService().teardown(session.composeProjectName());
        } catch (Exception e) {
          log.warn("VM preview teardown failed for run {}: {}", runId, e.getMessage());
        }
        mode = "vm";
      } else if (session.cloudRunServiceName() != null) {
        cleanupCloudRun(session.cloudRunServiceName(), session.imageUri());
        mode = "cloud-run";
      } else {
        cleanupCompose(session);
        mode = "docker";
      }

      if (!inFlightBuilds.containsKey(runId)) discardStagedContext(runId);
      broadcaster.emit(runId, new RunEvent("PREVIEW_STOPPED", runId, null, null, Instant.now()));
      log.info("Preview stopped for run {} (mode={})", runId, mode);

    } finally {
      stopping.remove(runId);
    }
    // A slot just opened — start the next queued preview if any
    if (isVmMode()) {
      drainPreviewQueue();
    }
  }

  /**
   * Rebuild a preview: stop the current session, re-detect project type, regenerate Dockerfile, and
   * start fresh. Preserves user-provided env vars from the last start.
   */
  public PreviewSession rebuild(String runId, AppUser user) {
    Map<String, String> preserved = lastEnvVars.getOrDefault(runId, Map.of());
    stop(runId);
    return start(runId, user, preserved);
  }

  /** Get the current preview session for a run. Returns null if no preview is active (IDLE). */
  public PreviewSession getStatus(String runId) {
    return active.get(runId);
  }

  /** Get logs from Docker Compose or Cloud Run for a running preview. */
  public String getLogs(String runId, int tailLines, String filter) {
    PreviewSession session = active.get(runId);
    if (session == null) return "";

    // VM mode: logs are on the remote VM, not available locally
    if (isVmMode()) {
      return "Preview running on VM — check VM logs via /api/v1/previews/" + runId + "/logs";
    }

    // Cloud Run mode: fetch logs via gcloud
    if (session.cloudRunServiceName() != null) {
      return getCloudRunLogs(session.cloudRunServiceName(), tailLines > 0 ? tailLines : 50);
    }

    // Docker mode: fetch logs via docker compose
    if (session.composeProjectName() == null) return "Preview is still initializing...";

    String service = null;
    if (filter != null && !filter.isBlank() && !"all".equalsIgnoreCase(filter)) {
      service = filter; // "app", "db", etc.
    }

    String logs =
        composeExecutor.logs(
            session.composeProjectName(), service, tailLines > 0 ? tailLines : 100);
    return logs.isEmpty() ? "No logs available yet." : logs;
  }

  // Allowed commands for container exec (Console feature)
  private static final java.util.Set<String> EXEC_ALLOWLIST =
      java.util.Set.of(
          "ls",
          "ps",
          "cat",
          "curl",
          "env",
          "df",
          "free",
          "netstat",
          "ss",
          "ping",
          "whoami",
          "hostname",
          "date",
          "uptime",
          "pwd");

  /**
   * Execute an allowlisted command inside the running preview app container. Only available in
   * Docker mode (not Cloud Run or VM).
   *
   * @param runId run owning the preview
   * @param cmd command name (must be in EXEC_ALLOWLIST)
   * @param args command arguments (must not contain shell metacharacters)
   * @return stdout/stderr from the container exec
   * @throws IllegalStateException if preview is not running in Docker mode
   * @throws IllegalArgumentException if command is not allowlisted or args are unsafe
   */
  public ExecResult execInContainer(String runId, String cmd, List<String> args) {
    PreviewSession session = active.get(runId);
    if (session == null || session.status() != PreviewStatus.RUNNING) {
      throw new IllegalStateException("Preview is not running for run " + runId);
    }
    if (session.composeProjectName() == null) {
      throw new IllegalStateException("Container exec is only available in Docker preview mode");
    }
    if (!EXEC_ALLOWLIST.contains(cmd)) {
      throw new IllegalArgumentException(
          "Command not allowed: "
              + cmd
              + ". Allowed: "
              + String.join(", ", EXEC_ALLOWLIST.stream().sorted().toList()));
    }
    // Reject args containing shell metacharacters to prevent injection. Audit 2026-05-12 review
    // item I #57: previous blocklist missed \ * ? ~ ( ) = ' " null-byte + ASCII control chars.
    // Best practice is ProcessBuilder arg-array (no shell evaluation) + drop the blocklist —
    // composeExecutor.execInService below already passes args as a List, so the blocklist is
    // defence-in-depth, not the sole protection.
    for (String arg : args) {
      for (int i = 0; i < arg.length(); i++) {
        char c = arg.charAt(i);
        switch (c) {
          case '|':
          case '&':
          case ';':
          case '$':
          case '`':
          case '>':
          case '<':
          case '(':
          case ')':
          case '\\':
          case '*':
          case '?':
          case '~':
          case '=':
          case '\'':
          case '"':
          case '\n':
          case '\r':
          case '\0':
            throw new IllegalArgumentException("Argument contains unsafe characters: " + arg);
          default:
            if (c < 0x20 && c != '\t') {
              throw new IllegalArgumentException("Argument contains control character: " + arg);
            }
        }
      }
      if (arg.contains("..")) {
        throw new IllegalArgumentException("Argument contains path-traversal sequence: " + arg);
      }
    }
    var fullCmd = new java.util.ArrayList<String>();
    fullCmd.add(cmd);
    fullCmd.addAll(args);
    log.info("[PreviewExec][{}] exec: {}", runId, fullCmd);
    return composeExecutor.execInService(
        session.composeProjectName(), "app", fullCmd, java.time.Duration.ofSeconds(10));
  }

  /** Fetch Cloud Run service logs via gcloud CLI. */
  private String getCloudRunLogs(String serviceName, int tailLines) {
    if (cloudRunClient() == null) return "Cloud Run client not available.";
    try {
      ProcessBuilder pb =
          new ProcessBuilder(
                  "gcloud",
                  "logging",
                  "read",
                  "resource.type=cloud_run_revision AND resource.labels.service_name="
                      + serviceName,
                  "--limit",
                  String.valueOf(Math.min(tailLines, 200)),
                  "--format",
                  "value(textPayload)",
                  "--freshness",
                  "10m",
                  "--order",
                  "asc")
              .redirectErrorStream(true);
      // RR-477: BoundedProcess drains gcloud output on a separate thread so the 30s timeout is
      // reachable while the child is alive, and caps the captured log. Reading to EOF first (the
      // old shape) let a hung gcloud with an open pipe block the request thread indefinitely, and
      // user-controlled preview logs could be arbitrarily large.
      BoundedProcess.Outcome outcome = BoundedProcess.run(pb, Duration.ofSeconds(30));
      if (!outcome.finished()) {
        return "Log fetch timed out.";
      }
      String output = outcome.output().strip();
      return output.isEmpty() ? "No logs available yet (Cloud Run may still be starting)." : output;
    } catch (Exception e) {
      log.warn("Failed to fetch Cloud Run logs for {}: {}", serviceName, e.getMessage());
      return "Failed to fetch logs: " + e.getMessage();
    }
  }

  private boolean isCloudRunMode() {
    return "cloud-run".equalsIgnoreCase(props.getMode());
  }

  private boolean isVmMode() {
    return "vm".equalsIgnoreCase(props.getMode());
  }

  // Private: build and start with VM

  private void buildAndStartVm(
      String runId,
      Path workspace,
      PreviewProjectType type,
      PreviewMode mode,
      String projectName,
      Map<String, String> envVars) {
    if (vmPreviewService() == null) {
      fail(
          runId,
          "VM preview mode configured but PreviewDeploymentService is not available. "
              + "Ensure preview.vm.enabled=true is set.",
          0);
      return;
    }

    try {
      // Phase 1: Detect database
      broadcaster.emit(runId, RunEvent.log(runId, null, "Detecting project dependencies..."));
      DatabaseType dbType = databaseDetector.detect(workspace);

      // Phase 2: Generate Dockerfile + docker-compose.yml (same as Docker path)
      updateSession(
          runId,
          s ->
              new PreviewSession(
                  s.runId(),
                  s.composeProjectName(),
                  type,
                  mode,
                  dbType,
                  PreviewStatus.BUILDING,
                  null,
                  0,
                  null,
                  s.startedAt(),
                  s.expiresAt(),
                  null,
                  null));
      broadcaster.emit(
          runId, RunEvent.log(runId, null, "Generating Dockerfile and compose config..."));

      PreviewArtifactWriter.writeDockerIgnore(workspace, dockerfileGen.dockerIgnore());
      backupIfExists(
          workspace.resolve("docker-compose.yml"), workspace.resolve("docker-compose.yml.user"));
      backupIfExists(
          workspace.resolve("docker-compose.yaml"), workspace.resolve("docker-compose.yaml.user"));
      String generatedDockerfile = dockerfileGen.generate(type, workspace, mode);
      backupDockerfileIfExists(workspace); // RR-386
      PreviewArtifactWriter.write(workspace, "Dockerfile", generatedDockerfile);
      log.info("VM preview Dockerfile for run {} (type={}):\n{}", runId, type, generatedDockerfile);

      // Generate docker-compose.yml with port 8080 (standard container port). RR-1050: thread the
      // validated env vars the user accepted at start() into the compose file so VM previews are
      // not silently deployed without their required API/DB/config values.
      Map<String, String> safeEnvVars = envVars != null ? envVars : Map.of();
      composeFileGen.generate(workspace, type, mode, dbType, safeEnvVars, 8080);

      // Phase 3: SCP + deploy to VM. RR-1042: pass the product session's authoritative TTL so the
      // VM registry/remote-script expiry matches the customer-facing promise instead of diverging
      // to the VM default.
      broadcaster.emit(runId, RunEvent.log(runId, null, "Deploying preview to VM..."));
      PreviewVmResult result =
          vmPreviewService().deploy(projectName, runId, workspace, props.getPreviewTtlMinutes());

      String previewUrl = result.getUrl();
      log.info("VM preview deployed for run {}: {}", runId, previewUrl);

      boolean cancelled;
      synchronized (active) {
        cancelled = !active.containsKey(runId);
        if (!cancelled) {
          updateSession(
              runId,
              s ->
                  new PreviewSession(
                      s.runId(),
                      result.getPreviewId(),
                      type,
                      mode,
                      null,
                      PreviewStatus.RUNNING,
                      previewUrl,
                      result.getPort(),
                      null,
                      s.startedAt(),
                      s.expiresAt(),
                      null,
                      null));

          broadcaster.emit(
              runId, new RunEvent("PREVIEW_READY", runId, null, previewUrl, Instant.now()));
        }
      }
      if (cancelled) {
        vmPreviewService().teardown(result.getPreviewId());
        return;
      }
      // Notify test execution pipeline
      if (testPreviewCoordinator() != null) {
        try {
          testPreviewCoordinator().onPreviewReady(runId, previewUrl);
        } catch (Exception e) {
          log.warn("Failed to notify test coordinator for run {}: {}", runId, e.getMessage());
        }
      }
    } catch (Exception e) {
      log.warn("VM preview deploy failed for run {}: {}", runId, e.getMessage());
      fail(runId, "VM preview failed: " + e.getMessage(), 0);
    }
  }

  /**
   * Drain one entry from the preview queue when a slot opens (called from {@link #stop}). Runs the
   * dequeued preview start in a virtual thread to avoid blocking the stop caller.
   */
  private void drainPreviewQueue() {
    if (previewQueue.isEmpty() || vmPreviewService() == null || !vmPreviewService().hasCapacity())
      return;
    synchronized (active) {
      QueuedPreview next = previewQueue.poll();
      if (next == null || !next.id().equals(inFlightBuilds.get(next.runId()))) return;
      Thread.ofVirtual().name("preview-queue-drain-" + next.runId()).start(next.dispatch());
    }
  }

  // Private: build and start with Cloud Run

  private void buildAndStartCloudRun(
      String runId,
      Path workspace,
      PreviewProjectType type,
      PreviewMode mode,
      String projectName,
      Map<String, String> envVars) {
    Instant previewStart = Instant.now();
    String shortId = runId.length() > 8 ? runId.substring(0, 8) : runId;
    String serviceName = "es-preview-" + shortId;
    String imageUri = null;

    try {
      if (artifactRegistryClient() == null || cloudRunClient() == null) {
        fail(
            runId,
            "Cloud Run preview mode requires ArtifactRegistryClient and CloudRunClient beans. "
                + "Check GCP deployment configuration.",
            0);
        return;
      }

      // Phase 1: Generate Dockerfile (Cloud Run-compatible, no ttyd for CLI projects)
      broadcaster.emit(
          runId,
          new RunEvent(
              "PREVIEW_ANALYZING", runId, null, "Generating Dockerfile...", Instant.now()));
      PreviewArtifactWriter.writeDockerIgnore(workspace, dockerfileGen.dockerIgnore());
      backupIfExists(
          workspace.resolve("docker-compose.yml"), workspace.resolve("docker-compose.yml.user"));
      backupIfExists(
          workspace.resolve("docker-compose.yaml"), workspace.resolve("docker-compose.yaml.user"));
      // Use Cloud Run-specific Dockerfile generator — handles $PORT env var,
      // and avoids ttyd (CLI_TERMINAL) which doesn't work on Cloud Run (WebSocket + 429 on startup
      // probe).
      String generatedDockerfile = dockerfileGen.generateForCloudRun(type, workspace);
      log.info(
          "Preview Dockerfile for run {} (type={}, cloud-run):\n{}",
          runId,
          type,
          generatedDockerfile);
      backupDockerfileIfExists(workspace); // RR-386
      PreviewArtifactWriter.write(workspace, "Dockerfile", generatedDockerfile);

      // Phase 2: Build Docker image — store Dockerfile in session for diagnostics
      final String dockerfileContent = generatedDockerfile;
      updateSession(
          runId,
          s ->
              new PreviewSession(
                  s.runId(),
                  s.composeProjectName(),
                  s.projectType(),
                  s.previewMode(),
                  s.databaseType(),
                  PreviewStatus.BUILDING,
                  s.url(),
                  0,
                  null,
                  s.startedAt(),
                  s.expiresAt(),
                  null,
                  null,
                  null,
                  dockerfileContent));
      broadcaster.emit(
          runId,
          new RunEvent("PREVIEW_BUILDING", runId, null, "Building Docker image...", Instant.now()));

      var buildResult = artifactRegistryClient().buildImage(workspace, "preview-" + shortId);
      imageUri = buildResult.imageTag();
      // Store build output in session for copilot/frontend diagnostics on failure
      final String buildOutput =
          buildResult.buildLog() != null
              ? buildResult
                  .buildLog()
                  .substring(Math.max(0, buildResult.buildLog().length() - 8000))
              : null;
      updateSession(
          runId,
          s ->
              new PreviewSession(
                  s.runId(),
                  s.composeProjectName(),
                  s.projectType(),
                  s.previewMode(),
                  s.databaseType(),
                  s.status(),
                  s.url(),
                  s.hostPort(),
                  s.errorMessage(),
                  s.startedAt(),
                  s.expiresAt(),
                  s.cloudRunServiceName(),
                  s.imageUri(),
                  buildOutput,
                  s.dockerfile()));
      log.info("Preview image built for run {}: {}", runId, imageUri);

      // Phase 3: Push image to Artifact Registry
      broadcaster.emit(
          runId,
          new RunEvent(
              "PREVIEW_BUILDING", runId, null, "Pushing image to registry...", Instant.now()));
      if (!active.containsKey(runId)) return;
      artifactRegistryClient().pushImage(imageUri);
      if (!active.containsKey(runId)) {
        cleanupCloudRun(null, imageUri);
        return;
      }

      // Phase 4: Deploy to Cloud Run (preserve buildOutput/dockerfile in session)
      updateSession(
          runId,
          s ->
              new PreviewSession(
                  s.runId(),
                  s.composeProjectName(),
                  s.projectType(),
                  s.previewMode(),
                  s.databaseType(),
                  PreviewStatus.STARTING,
                  s.url(),
                  0,
                  null,
                  s.startedAt(),
                  s.expiresAt(),
                  null,
                  null,
                  s.buildOutput(),
                  s.dockerfile()));
      broadcaster.emit(
          runId,
          new RunEvent(
              "PREVIEW_STARTING", runId, null, "Deploying to Cloud Run...", Instant.now()));

      // Cloud Run always uses port 8080 — generateForCloudRun() normalizes all ports to 8080
      CloudRunClient.DeployResult deployResult =
          cloudRunClient().deployPreview(serviceName, imageUri, "1", "512Mi", envVars, 8080);

      String previewUrl = deployResult.serviceUrl();
      if (previewUrl == null || previewUrl.isBlank()) {
        fail(runId, "Cloud Run deploy succeeded but returned no service URL.", 0);
        cleanupCloudRun(serviceName, imageUri);
        return;
      }

      // Phase 5: Health check against Cloud Run URL
      broadcaster.emit(
          runId,
          new RunEvent(
              "PREVIEW_STARTING",
              runId,
              null,
              "Waiting for Cloud Run service to be ready...",
              Instant.now()));

      boolean healthy = cloudRunClient().healthCheck(previewUrl);
      if (!healthy) {
        // Fetch Cloud Run logs to include in the error for diagnostics
        String crLogs = getCloudRunLogs(serviceName, 30);
        String errorDetail = "Cloud Run health check failed for " + previewUrl;
        if (crLogs != null
            && !crLogs.isBlank()
            && !crLogs.startsWith("No logs")
            && !crLogs.startsWith("Failed to fetch")) {
          errorDetail += "\n\nCloud Run logs:\n" + crLogs;
        }
        fail(runId, errorDetail, 0);
        cleanupCloudRun(serviceName, imageUri);
        return;
      }

      // Success!
      if (!active.containsKey(runId)) {
        // Was stopped while starting — clean up Cloud Run
        cleanupCloudRun(serviceName, imageUri);
        return;
      }

      boolean cancelled;
      synchronized (active) {
        cancelled = !active.containsKey(runId);
        if (!cancelled) {
          final String finalUrl = previewUrl;
          final String finalServiceName = serviceName;
          final String finalImageUri = imageUri;
          updateSession(
              runId,
              s ->
                  new PreviewSession(
                      s.runId(),
                      s.composeProjectName(),
                      s.projectType(),
                      s.previewMode(),
                      s.databaseType(),
                      PreviewStatus.RUNNING,
                      finalUrl,
                      0,
                      null,
                      s.startedAt(),
                      s.expiresAt(),
                      finalServiceName,
                      finalImageUri));
          broadcaster.emit(
              runId, new RunEvent("PREVIEW_READY", runId, null, previewUrl, Instant.now()));
        }
      }
      if (cancelled) {
        cleanupCloudRun(serviceName, imageUri);
        return;
      }
      // Notify test execution pipeline
      if (testPreviewCoordinator() != null) {
        try {
          testPreviewCoordinator().onPreviewReady(runId, previewUrl);
        } catch (Exception e) {
          log.warn("Failed to notify test coordinator for run {}: {}", runId, e.getMessage());
        }
      }

      Timer.builder(PREVIEW_DURATION)
          .register(meterRegistry)
          .record(Duration.between(previewStart, Instant.now()));
      log.info("Cloud Run preview ready for run {} at {}", runId, previewUrl);

    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      // Store Cloud Run metadata in session so fail() can clean up (preserve
      // buildOutput/dockerfile)
      if (!active.containsKey(runId)) {
        cleanupCloudRun(serviceName, imageUri);
        return;
      }
      final String failServiceName = serviceName;
      final String failImageUri = imageUri;
      updateSession(
          runId,
          s ->
              new PreviewSession(
                  s.runId(),
                  s.composeProjectName(),
                  s.projectType(),
                  s.previewMode(),
                  s.databaseType(),
                  s.status(),
                  s.url(),
                  s.hostPort(),
                  s.errorMessage(),
                  s.startedAt(),
                  s.expiresAt(),
                  failServiceName,
                  failImageUri,
                  s.buildOutput(),
                  s.dockerfile()));
      fail(runId, "Cloud Run preview failed: " + e.getMessage(), 0);
    } catch (Exception e) {
      if (!active.containsKey(runId)) {
        cleanupCloudRun(serviceName, imageUri);
        return;
      }
      final String failServiceName = serviceName;
      final String failImageUri = imageUri;
      updateSession(
          runId,
          s ->
              new PreviewSession(
                  s.runId(),
                  s.composeProjectName(),
                  s.projectType(),
                  s.previewMode(),
                  s.databaseType(),
                  s.status(),
                  s.url(),
                  s.hostPort(),
                  s.errorMessage(),
                  s.startedAt(),
                  s.expiresAt(),
                  failServiceName,
                  failImageUri,
                  s.buildOutput(),
                  s.dockerfile()));
      fail(runId, "Unexpected error in Cloud Run preview: " + e.getMessage(), 0);
      log.error("Cloud Run preview build/start failed for run {}", runId, e);
    }
  }

  private void cleanupCloudRun(String serviceName, String imageUri) {
    if (cloudRunClient() == null) return;
    try {
      if (serviceName != null) {
        cloudRunClient().deleteService(serviceName);
      }
    } catch (Exception e) {
      log.warn("Failed to cleanup Cloud Run service {}: {}", serviceName, e.getMessage());
    }
    try {
      if (imageUri != null) {
        cloudRunClient().deleteImage(imageUri);
      }
    } catch (Exception e) {
      log.warn("Failed to cleanup image {}: {}", imageUri, e.getMessage());
    }
  }

  // Private: build + push + hand off to preview-engine
  //
  // Active only when `preview.engine.route-via=true`. Main app stops being a
  // runtime owner in this path — it builds + pushes the image; preview-
  // engine pulls, runs, health-probes, and owns the container.
  private void buildAndStartViaEngine(
      String runId,
      Path workspace,
      PreviewProjectType type,
      PreviewMode mode,
      String projectName,
      Map<String, String> envVars,
      String ownerUserId,
      String ownerTier,
      int ttlSeconds) {
    try {
      updateSession(
          runId,
          s ->
              new PreviewSession(
                  s.runId(),
                  s.composeProjectName(),
                  s.projectType(),
                  s.previewMode(),
                  s.databaseType(),
                  PreviewStatus.BUILDING,
                  s.url(),
                  s.hostPort(),
                  null,
                  s.startedAt(),
                  s.expiresAt()));
      broadcaster.emit(
          runId,
          new RunEvent(
              "PREVIEW_BUILDING",
              runId,
              null,
              "Preview-engine handoff: building & pushing image…",
              Instant.now()));

      PreviewArtifactWriter.writeDockerIgnore(workspace, dockerfileGen.dockerIgnore());
      String generatedDockerfile = dockerfileGen.generate(type, workspace, mode);
      Path dockerfilePath = workspace.resolve("Dockerfile");
      backupDockerfileIfExists(workspace); // RR-386
      PreviewArtifactWriter.write(workspace, "Dockerfile", generatedDockerfile);
      log.info(
          "[{}] preview-engine handoff starting — workspace={}, type={}", runId, workspace, type);

      var result =
          engineHandoff()
              .start(
                  runId,
                  workspace,
                  dockerfilePath,
                  type,
                  ownerUserId,
                  ownerTier,
                  ttlSeconds,
                  envVars);

      boolean cancelled;
      synchronized (active) {
        cancelled = !active.containsKey(runId);
        if (!cancelled) {
          enginePreviewIds.put(runId, result.previewId());
          updateSession(
              runId,
              s ->
                  new PreviewSession(
                      s.runId(),
                      s.composeProjectName(),
                      s.projectType(),
                      s.previewMode(),
                      s.databaseType(),
                      PreviewStatus.RUNNING,
                      result.previewUrl(),
                      s.hostPort(),
                      null,
                      s.startedAt(),
                      s.expiresAt()));
          broadcaster.emit(
              runId,
              new RunEvent(
                  "PREVIEW_READY",
                  runId,
                  null,
                  "Preview ready: " + result.previewUrl(),
                  Instant.now()));
        }
      }
      if (cancelled) {
        engineHandoff().stop(result.previewId());
        return;
      }
      log.info(
          "[{}] preview-engine READY — previewId={} url={} (imageRef={}, cacheHit={})",
          runId,
          result.previewId(),
          result.previewUrl(),
          result.imageRef(),
          result.skippedBuild());
    } catch (Exception e) {
      // 2026-05-06 — distinguish "docker daemon not running" (expected in local dev / CI
      // boxes that don't run docker) from real preview-engine bugs. The daemon-down case
      // is a known-good degradation; the run itself completed fine BEFORE preview engaged,
      // so we want exactly ONE concise WARN line, no stack trace, no docker-CLI dump.
      // The strings below are the docker CLI's stable wording when the unix socket can't
      // be reached.
      String msg = e.getMessage() == null ? "" : e.getMessage();
      boolean dockerDaemonDown =
          msg.contains("docker daemon")
              || msg.contains("docker.sock")
              || msg.contains("Cannot connect to the Docker daemon")
              || (msg.contains("dial unix") && msg.contains("docker"));
      if (dockerDaemonDown) {
        log.warn(
            "[{}] preview skipped — Docker daemon not reachable. Run completed normally; only"
                + " the auto-preview was skipped. Start Docker Desktop to enable previews.",
            runId);
        // Pass a short message into fail() so the downstream WARN line ("Preview failed
        // for run X: ...") doesn't dump the full docker-CLI output.
        fail(runId, "Docker daemon not reachable; preview skipped", 0);
      } else {
        log.error("[{}] preview-engine handoff failed: {}", runId, e.getMessage(), e);
        fail(runId, "preview-engine handoff failed: " + e.getMessage(), 0);
      }
    }
  }

  // Private: build and start with Docker Compose

  private void buildAndStart(
      String runId,
      Path workspace,
      PreviewProjectType type,
      PreviewMode mode,
      String projectName,
      Map<String, String> envVars) {
    Instant deadline = Instant.now().plusSeconds(props.getTotalStartupTimeoutSeconds());
    Instant previewStart = Instant.now();
    int hostPort = 0;

    try {
      // Phase 1: Detect database
      checkDeadline(deadline, "database detection");
      broadcaster.emit(
          runId,
          new RunEvent(
              "PREVIEW_ANALYZING",
              runId,
              null,
              "Detecting project dependencies...",
              Instant.now()));

      DatabaseType dbType = databaseDetector.detect(workspace);
      if (dbType != null) {
        log.info("Preview for run {}: detected database {}", runId, dbType);
        updateSession(
            runId,
            s ->
                new PreviewSession(
                    s.runId(),
                    s.composeProjectName(),
                    s.projectType(),
                    s.previewMode(),
                    dbType,
                    PreviewStatus.ANALYZING,
                    s.url(),
                    s.hostPort(),
                    null,
                    s.startedAt(),
                    s.expiresAt()));
      }

      // Phase 2: Generate Dockerfile (standard, no Cloud Run port patching)
      checkDeadline(deadline, "Dockerfile generation");
      PreviewArtifactWriter.writeDockerIgnore(workspace, dockerfileGen.dockerIgnore());
      // Backup user's docker-compose/Dockerfile if they exist (our generated ones take precedence)
      backupIfExists(
          workspace.resolve("docker-compose.yml"), workspace.resolve("docker-compose.yml.user"));
      backupIfExists(
          workspace.resolve("docker-compose.yaml"), workspace.resolve("docker-compose.yaml.user"));
      String generatedDockerfile = dockerfileGen.generate(type, workspace, mode);
      log.info("Preview Dockerfile for run {} (type={}):\n{}", runId, type, generatedDockerfile);
      backupDockerfileIfExists(workspace); // RR-386
      PreviewArtifactWriter.write(workspace, "Dockerfile", generatedDockerfile);

      // Phase 3: Allocate port + generate docker-compose.yml
      checkDeadline(deadline, "compose file generation");
      hostPort = portPool.allocate(runId);
      Path composeFile = composeFileGen.generate(workspace, type, mode, dbType, envVars, hostPort);
      log.info("Preview compose file for run {} at port {}", runId, hostPort);

      // Phase 4: docker compose up --build (build + start containers)
      Instant buildStart = Instant.now();
      final int buildPort = hostPort;
      updateSession(
          runId,
          s ->
              new PreviewSession(
                  s.runId(),
                  s.composeProjectName(),
                  s.projectType(),
                  s.previewMode(),
                  s.databaseType(),
                  PreviewStatus.BUILDING,
                  s.url(),
                  buildPort,
                  null,
                  s.startedAt(),
                  s.expiresAt()));
      broadcaster.emit(
          runId,
          new RunEvent(
              "PREVIEW_BUILDING", runId, null, "Building & starting containers...", Instant.now()));

      long remainingSeconds = Duration.between(Instant.now(), deadline).toSeconds();
      String upOutput =
          composeExecutor.up(
              composeFile, projectName, Duration.ofSeconds(Math.max(30, remainingSeconds)));
      log.info("Preview compose up output for run {}: {}", runId, upOutput);
      if (!active.containsKey(runId)) {
        cleanupOnFailure(runId, projectName, hostPort);
        return;
      }

      Timer.builder(PREVIEW_BUILD_DURATION)
          .register(meterRegistry)
          .record(Duration.between(buildStart, Instant.now()));

      // Verify containers are actually running after compose up
      if (!composeExecutor.isRunning(projectName)) {
        String upLogs = composeExecutor.logs(projectName, null, 30);
        String errMsg = "Containers failed to start after docker compose up.";
        if (!upLogs.isBlank()) errMsg += "\n" + upLogs;
        else if (!upOutput.isBlank()) errMsg += "\nCompose output:\n" + upOutput;
        fail(runId, errMsg, hostPort);
        return;
      }

      // Wait for DB service to become healthy before checking the app
      if (dbType != null) {
        checkDeadline(deadline, "database readiness");
        try {
          composeExecutor.waitForHealthy(projectName, "db", Duration.ofSeconds(30));
        } catch (PreviewException e) {
          log.warn(
              "DB health check failed for run {}: {} — continuing to app health check",
              runId,
              e.getMessage());
        }
      }

      // Brief pause to let Docker port mapping stabilize after compose up
      try {
        Thread.sleep(5000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }

      // Quick TCP reachability check — if the port isn't reachable at all, fail fast with a clear
      // message
      if (!isPortReachable(hostPort)) {
        log.warn(
            "Port {} is not reachable after compose up for run {} — checking if port is blocked",
            hostPort,
            runId);
        // Wait a bit more and retry in case of slow Docker port mapping
        try {
          Thread.sleep(5000);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        if (!isPortReachable(hostPort)) {
          String containerLogs = composeExecutor.logs(projectName, null, 15);
          fail(
              runId,
              "Port "
                  + hostPort
                  + " is not reachable on the host. "
                  + "This port may be blocked by a firewall or already in use by another process. "
                  + "Container logs:\n"
                  + containerLogs,
              hostPort);
          return;
        }
      }

      // Phase 5: Build preview URL
      // Priority: Caddy proxy → Spring Boot proxy (PreviewProxyFilter) → fallback host → localhost
      String previewUrl;
      if (caddyProxy() != null) {
        try {
          caddyProxy().addRoute(runId, hostPort);
        } catch (PreviewException e) {
          log.error("Caddy route creation failed for preview {}: {}", runId, e.getMessage());
          fail(runId, "Proxy route creation failed: " + e.getMessage(), hostPort);
          return;
        }
        previewUrl = caddyProxy().buildUrl(runId);
      } else if (props.getProxy().isEnabled()) {
        // Spring Boot preview proxy mode — PreviewProxyFilter handles preview-*.executespec.ai
        // Traffic flows: LB → Spring Boot :8080 → PreviewProxyFilter → localhost:{port}
        // RR-158: the host label is an unguessable per-preview capability, not a runId prefix.
        previewUrl =
            "https://preview-" + portPool.hostLabel(runId) + "." + props.getPreviewDomain();
      } else {
        // Fallback: direct port access (local dev only).
        String fallbackHost = props.getFallbackHost();
        if (fallbackHost != null && !fallbackHost.isBlank()) {
          previewUrl = fallbackHost + ":" + hostPort;
        } else {
          previewUrl = "http://localhost:" + hostPort;
        }
      }

      // Phase 6: Health check
      checkDeadline(deadline, "health check");
      final int allocatedPort = hostPort;
      updateSession(
          runId,
          s ->
              new PreviewSession(
                  s.runId(),
                  s.composeProjectName(),
                  s.projectType(),
                  s.previewMode(),
                  s.databaseType(),
                  PreviewStatus.STARTING,
                  previewUrl,
                  allocatedPort,
                  null,
                  s.startedAt(),
                  s.expiresAt()));
      broadcaster.emit(
          runId,
          new RunEvent(
              "PREVIEW_STARTING",
              runId,
              null,
              "Waiting for application to be ready...",
              Instant.now()));

      // Health check directly against localhost:{port} (more reliable than going through Caddy).
      // Audit 2026-05-12 review item K #62: this bypasses Caddy / PreviewProxyFilter / Cloud
      // Run frontend — a mis-routed proxy will show "green" status while real preview traffic
      // hits a 502. Acceptable today because the Caddy config is templated + tested; the
      // proper follow-up is a second health check via the public preview URL right before
      // marking RUNNING, so both layers are verified.
      boolean healthy = healthCheck("http://localhost:" + hostPort, deadline);
      if (!healthy) {
        // Include container logs in the error message so the user can diagnose
        String containerLogs = composeExecutor.logs(projectName, null, 30);
        boolean running = composeExecutor.isRunning(projectName);
        log.warn(
            "Health check failed for run {}. Containers running: {}. Logs:\n{}",
            runId,
            running,
            containerLogs);

        var errorMsg =
            new StringBuilder("Application health check failed on http://localhost:" + hostPort);
        errorMsg.append("\nContainers running: ").append(running);
        if (!containerLogs.isBlank()) {
          errorMsg
              .append("\nProcess output (")
              .append(containerLogs.lines().count())
              .append(" lines):\n")
              .append(containerLogs);
        } else {
          errorMsg.append(
              "\nNo container logs available — containers may have crashed on startup.");
        }
        fail(runId, errorMsg.toString(), hostPort);
        return;
      }

      // Success!

      boolean cancelled;
      synchronized (active) {
        cancelled = !active.containsKey(runId);
        if (!cancelled) {
          final int finalPort = hostPort;
          updateSession(
              runId,
              s ->
                  new PreviewSession(
                      s.runId(),
                      s.composeProjectName(),
                      s.projectType(),
                      s.previewMode(),
                      s.databaseType(),
                      PreviewStatus.RUNNING,
                      previewUrl,
                      finalPort,
                      null,
                      s.startedAt(),
                      s.expiresAt()));
          broadcaster.emit(
              runId, new RunEvent("PREVIEW_READY", runId, null, previewUrl, Instant.now()));
        }
      }
      if (cancelled) {
        cleanupOnFailure(runId, projectName, hostPort);
        return;
      }
      // Notify test execution pipeline that preview is ready
      if (testPreviewCoordinator() != null) {
        try {
          testPreviewCoordinator().onPreviewReady(runId, previewUrl);
        } catch (Exception e) {
          log.warn("Failed to notify test coordinator for run {}: {}", runId, e.getMessage());
        }
      }

      Timer.builder(PREVIEW_DURATION)
          .register(meterRegistry)
          .record(Duration.between(previewStart, Instant.now()));
      log.info(
          "Preview ready for run {} at {} (port={}, db={})", runId, previewUrl, hostPort, dbType);

    } catch (DeadlineExceededException e) {
      Counter.builder(PREVIEW_FAILURES)
          .tag("reason", "timeout")
          .register(meterRegistry)
          .increment();
      releaseSlotOnce(runId); // RR-474
      cleanupOnFailure(runId, projectName, hostPort);
      updateSession(
          runId,
          s ->
              new PreviewSession(
                  s.runId(),
                  s.composeProjectName(),
                  s.projectType(),
                  s.previewMode(),
                  s.databaseType(),
                  PreviewStatus.TIMED_OUT,
                  s.url(),
                  s.hostPort(),
                  "Preview startup timed out after "
                      + props.getTotalStartupTimeoutSeconds()
                      + "s during: "
                      + e.getPhase(),
                  s.startedAt(),
                  s.expiresAt()));
      broadcaster.emit(
          runId,
          new RunEvent(
              "PREVIEW_TIMED_OUT",
              runId,
              null,
              "Timed out during: " + e.getPhase(),
              Instant.now()));
      log.warn("Preview timed out for run {} during: {}", runId, e.getPhase());

      // NOTE: the former `catch (IOException)` arm became unreachable when the framework-artifact
      // writes moved to PreviewArtifactWriter, which reports failures as PreviewException.
    } catch (PreviewException e) {
      fail(runId, e.getMessage(), hostPort);
    } catch (Exception e) {
      fail(runId, "Unexpected error: " + e.getMessage(), hostPort);
      log.error("Preview build/start failed for run {}", runId, e);
    }
  }

  private boolean healthCheck(String url, Instant deadline) {
    String lastError = null;
    for (int attempt = 1; attempt <= HEALTH_CHECK_RETRIES; attempt++) {
      if (Instant.now().isAfter(deadline)) {
        log.warn(
            "Health check deadline exceeded after {} attempts (last error: {})",
            attempt - 1,
            lastError);
        return false;
      }

      try {
        HttpRequest request =
            HttpRequest.newBuilder()
                .uri(URI.create(url))
                .GET()
                .timeout(Duration.ofSeconds(5))
                .build();
        HttpResponse<Void> response =
            httpClient.send(request, HttpResponse.BodyHandlers.discarding());

        // Audit 2026-05-12 review item K #61: previously {@code < 500} counted ANY 4xx as
        // healthy. Customer SaaS apps that return 401 on root path then look green to
        // operators but red to end-users. Treat 2xx/3xx as healthy; 4xx as "reachable but
        // sus" → pass with WARN; 5xx as unhealthy.
        int code = response.statusCode();
        if (code < 400) {
          log.info("Health check passed for {} (status={}, attempt {})", url, code, attempt);
          return true;
        }
        if (code < 500) {
          log.warn(
              "Health check '{}' reachable but returned {} — accepting as healthy"
                  + " (preview may need auth)",
              url,
              code);
          return true;
        }
        lastError = "HTTP " + code;
        log.info(
            "Health check attempt {}/{} for {}: status={}",
            attempt,
            HEALTH_CHECK_RETRIES,
            url,
            response.statusCode());
      } catch (Exception e) {
        lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
        // Log every 5th attempt at INFO to avoid flooding but ensure visibility
        if (attempt % 5 == 1 || attempt == HEALTH_CHECK_RETRIES) {
          log.info(
              "Health check attempt {}/{} for {}: {}",
              attempt,
              HEALTH_CHECK_RETRIES,
              url,
              lastError);
        } else {
          log.debug(
              "Health check attempt {}/{} for {}: {}",
              attempt,
              HEALTH_CHECK_RETRIES,
              url,
              lastError);
        }
      }

      try {
        Thread.sleep(HEALTH_CHECK_INTERVAL_MS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
    log.warn(
        "Health check failed after {} attempts for {} (last error: {})",
        HEALTH_CHECK_RETRIES,
        url,
        lastError);
    return false;
  }

  /**
   * Quick TCP-level reachability check — verifies the port is accepting connections. Does NOT check
   * HTTP status, just that something is listening.
   */
  private boolean isPortReachable(int port) {
    try (var socket = new java.net.Socket()) {
      socket.connect(new java.net.InetSocketAddress("localhost", port), 3000);
      return true;
    } catch (IOException e) {
      return false;
    }
  }

  /**
   * RR-386: preserve a customer/agent-authored {@code Dockerfile} before a preview overwrites it
   * with the generated one. Previously only the compose files were backed up, so starting a preview
   * silently replaced a deliverable {@code Dockerfile}, polluting later iterate/sync/push and
   * making the inspected workspace diverge from the PR and validation evidence. Mirrors the {@code
   * .user} backup convention so the original can be restored.
   */
  private void backupDockerfileIfExists(Path workspace) {
    backupIfExists(workspace.resolve("Dockerfile"), workspace.resolve("Dockerfile.user"));
  }

  /**
   * Rename a file if it exists — used to backup user-generated docker-compose/Dockerfile before we
   * overwrite with our generated ones.
   */
  private void backupIfExists(Path source, Path dest) {
    try {
      if (Files.exists(source)) {
        Files.move(source, dest, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        log.info("Backed up user file: {} -> {}", source.getFileName(), dest.getFileName());
      }
    } catch (IOException e) {
      log.warn("Failed to backup {}: {}", source, e.getMessage());
    }
  }

  private void releaseSlotOnce(String runId) {
    var reservation = reservations.remove(runId);
    if (reservation != null) {
      Metrics.ACTIVE_PREVIEWS.decrementAndGet();
      globalPreviewLimiter.release(reservation.userId());
    }
  }

  private void checkDeadline(Instant deadline, String phase) {
    if (Instant.now().isAfter(deadline)) {
      throw new DeadlineExceededException(phase);
    }
  }

  private void fail(String runId, String message, int hostPort) {
    Counter.builder(PREVIEW_FAILURES)
        .tag("reason", classifyFailureReason(message))
        .register(meterRegistry)
        .increment();
    releaseSlotOnce(runId); // RR-474

    PreviewSession session = active.get(runId);
    if (session != null) {
      if (isVmMode()) {
        // VM mode: no local cleanup needed, VM state is managed by PreviewDeploymentService
      } else if (session.cloudRunServiceName() != null) {
        cleanupCloudRun(session.cloudRunServiceName(), session.imageUri());
      } else {
        cleanupOnFailure(runId, session.composeProjectName(), hostPort);
      }
    }

    updateSession(
        runId,
        s ->
            new PreviewSession(
                s.runId(),
                s.composeProjectName(),
                s.projectType(),
                s.previewMode(),
                s.databaseType(),
                PreviewStatus.FAILED,
                s.url(),
                s.hostPort(),
                message,
                s.startedAt(),
                s.expiresAt(),
                s.cloudRunServiceName(),
                s.imageUri(),
                s.buildOutput(),
                s.dockerfile()));
    broadcaster.emit(runId, new RunEvent("PREVIEW_FAILED", runId, null, message, Instant.now()));
    // Keep FAILED session in active map so clients can see error via GET /preview/status.
    // TTL cleanup (cleanupExpired) will remove it after expiry. start() clears FAILED on retry.
    log.warn("Preview failed for run {}: {}", runId, message);
  }

  private boolean isCaddyRemovalPending(String runId) {
    return caddyProxy() != null && caddyProxy().pending(runId);
  }

  private void cleanupCompose(PreviewSession session) {
    // Tear down Docker Compose project
    if (session.composeProjectName() != null) {
      try {
        composeExecutor.down(session.composeProjectName(), true);
      } catch (Exception e) {
        log.warn(
            "Failed to stop compose project {} for run {}: {}",
            session.composeProjectName(),
            session.runId(),
            e.getMessage());
      }
    }

    // Remove Caddy route
    if (caddyProxy() != null) {
      caddyProxy().removeRoute(session.runId());
    }

    // Release port
    if (!isCaddyRemovalPending(session.runId())) portPool.release(session.runId());
  }

  private void cleanupOnFailure(String runId, String projectName, int hostPort) {
    if (projectName != null) {
      try {
        composeExecutor.down(projectName, true);
      } catch (Exception e) {
        log.debug("Cleanup: failed to stop compose project {}: {}", projectName, e.getMessage());
      }
    }
    if (caddyProxy() != null) {
      caddyProxy().removeRoute(runId);
    }
    if (hostPort > 0 && !isCaddyRemovalPending(runId)) {
      portPool.release(runId);
    }
  }

  private static String classifyFailureReason(String message) {
    if (message == null) return "unknown";
    String lower = message.toLowerCase();
    if (lower.contains("health check")) return "health_check";
    if (lower.contains("build") || lower.contains("docker")) return "build";
    if (lower.contains("compose")) return "compose";
    return "other";
  }

  private void runPreviewBuild(String runId, java.util.UUID buildId, Runnable build) {
    try {
      PreviewSession current = active.get(runId);
      if (current == null || !buildId.equals(inFlightBuilds.get(runId))) return;
      if (current.isExpired()) {
        stop(runId);
        return;
      }
      if (current.status() == PreviewStatus.QUEUED) {
        var run = stateStore.findRun(runId);
        if (!props.isEnabled()
            || run.isEmpty()
            || !PREVIEW_ALLOWED_STATUSES.contains(run.get().getStatus())
            || (workspaceResolver != null
                && !workspaceResolver.matchesGeneration(
                    restoreService.ensureWorkspaceAvailable(runId),
                    current.workspaceGeneration()))) {
          stop(runId);
          return;
        }
      }
      if (active.containsKey(runId)) build.run();
    } catch (RuntimeException failure) {
      log.warn("Preview build failed for {}", runId, failure);
      if (active.containsKey(runId)) fail(runId, "Preview build failed", 0);
    } finally {
      synchronized (active) {
        if (!active.containsKey(runId)) discardStagedContext(runId);
        inFlightBuilds.remove(runId, buildId);
      }
    }
  }

  private void discardStagedContext(String runId) {
    Path staged = stagedContexts.remove(runId);
    if (staged != null && workspaceResolver != null) workspaceResolver.discard(staged);
  }

  private void updateSession(
      String runId, java.util.function.UnaryOperator<PreviewSession> updater) {
    active.computeIfPresent(
        runId, (k, old) -> updater.apply(old).withWorkspaceGeneration(old.workspaceGeneration()));
  }

  private String composeProjectName(String runId) {
    String safe = runId.replaceAll("[^a-zA-Z0-9]", "").toLowerCase();
    return COMPOSE_PREFIX + safe.substring(0, Math.min(12, safe.length()));
  }

  private int getMaxConcurrent(String tier) {
    // RR-166: PRO_PLUS and BYOK are paid canonical tiers (see AdminMutationValues); the prior
    // switch
    // recognised only ENTERPRISE/TEAM/PRO and dropped every other tier — including PRO+ and BYOK —
    // into the FREE limit, throttling paying customers to a single preview. Map the paid solo/team
    // tiers to the high (enterprise/team) allowance.
    String canonical = tier == null ? "" : tier.toUpperCase();
    return switch (canonical) {
      case "ENTERPRISE", "TEAM", "BYOK", "PRO_PLUS" -> props.getConcurrency().getEnterpriseMax();
      case "PRO" -> props.getConcurrency().getProMax();
      default -> props.getConcurrency().getFreeMax();
    };
  }

  @Scheduled(fixedRate = 60000)
  void cleanupExpired() {
    for (var session : List.copyOf(active.values())) {
      if (!session.isExpired()) continue;
      String runId = session.runId();
      try {
        if (isVmMode() && session.status() == PreviewStatus.RUNNING && vmPreviewService() != null) {
          String vmId = session.composeProjectName();
          if (!vmPreviewService().expireIfDue(vmId)) {
            Instant expiry = vmPreviewService().expiry(vmId);
            if (expiry != null) active.replace(runId, session, session.withExpiry(expiry));
            continue;
          }
        }
        stopIfCurrent(runId, session);
      } catch (RuntimeException failure) {
        log.warn("Preview expiry deferred for {}", runId, failure);
      }
    }
    if (isVmMode()) drainPreviewQueue();
  }

  /**
   * Orphan cleanup: find Docker Compose projects and Cloud Run services with our prefix that are
   * not in our active map (e.g., from a previous server instance).
   */
  @Scheduled(fixedRate = 1800000) // every 30 minutes
  void cleanupOrphans() {
    if (!props.getCleanup().isOrphanDiscoveryEnabled()) {
      return;
    }
    // Docker Compose orphans
    try {
      List<String> projects = composeExecutor.listProjects(COMPOSE_PREFIX);
      Set<String> activeProjects = ConcurrentHashMap.newKeySet();
      active.values().forEach(s -> activeProjects.add(s.composeProjectName()));

      for (String project : projects) {
        if (!activeProjects.contains(project)) {
          log.info("Tearing down orphaned preview compose project: {}", project);
          composeExecutor.down(project, true);
        }
      }
    } catch (Exception e) {
      log.warn("Docker orphan cleanup failed: {}", e.getMessage());
    }

    // Cloud Run orphans
    if (cloudRunClient() != null) {
      try {
        List<String> services = cloudRunClient().listPreviewServices();
        Set<String> activeServices = ConcurrentHashMap.newKeySet();
        active.values().stream()
            .filter(s -> s.cloudRunServiceName() != null)
            .forEach(s -> activeServices.add(s.cloudRunServiceName()));

        for (String service : services) {
          if (!activeServices.contains(service)) {
            log.info("Deleting orphaned Cloud Run preview service: {}", service);
            cloudRunClient().deleteService(service);
          }
        }
      } catch (Exception e) {
        log.warn("Cloud Run orphan cleanup failed: {}", e.getMessage());
      }
    }
  }

  @PreDestroy
  void shutdownAll() {
    if (!props.getCleanup().isTeardownOnShutdown()) {
      if (!active.isEmpty()) {
        log.info(
            "Preserving {} active previews across JVM shutdown; TTL cleanup remains authoritative",
            active.size());
      }
      return;
    }
    int count = active.size();
    if (count > 0) {
      log.info("Shutting down {} active previews", count);
      active.keySet().forEach(this::stop);
    }
  }

  public record PreviewAnalysis(
      DatabaseType databaseType, List<EnvVarDetector.DetectedEnvVar> requiredEnvVars) {}
}
