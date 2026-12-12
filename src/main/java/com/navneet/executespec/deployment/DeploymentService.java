package com.navneet.executespec.deployment;

import static com.navneet.executespec.config.CustomMetricsConfig.*;

import java.io.IOException;
import java.nio.file.Path;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import jakarta.annotation.PostConstruct;

import com.navneet.executespec.auth.entity.TierConfig;
import com.navneet.executespec.auth.repository.TierConfigRepository;
import com.navneet.executespec.auth.service.TierEnforcementService;
import com.navneet.executespec.config.AgentProperties;
import com.navneet.executespec.contractsurface.BrownfieldHttpContractGuard;
import com.navneet.executespec.deployment.strategy.DeploymentStrategy;
import com.navneet.executespec.integration.scm.PublicationAdmissionService;
import com.navneet.executespec.sse.RunEvent;
import com.navneet.executespec.sse.SseBroadcaster;
import com.navneet.executespec.state.StateStore;
import com.navneet.executespec.state.entity.Deployment;
import com.navneet.executespec.state.entity.Deployment.DeployStatus;
import com.navneet.executespec.state.entity.PipelineRun;
import com.navneet.executespec.state.entity.RunRepo;
import com.navneet.executespec.state.repository.DeploymentRepository;
import com.navneet.executespec.state.repository.RunRepoRepository;

import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import io.micrometer.context.ContextSnapshotFactory;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
@RequiredArgsConstructor
public class DeploymentService {

  private final DeploymentProperties props;
  private final AgentProperties agentProps;
  private final DeploymentRepository deploymentRepo;
  private final RunRepoRepository runRepoRepo;
  private final DockerfileGenerator dockerfileGenerator;
  private final ArtifactRegistryClient artifactRegistry;
  private final CloudRunClient cloudRun;
  private final DeploymentGitHubService gitHubService;
  private final SseBroadcaster sseBroadcaster;
  private final StateStore stateStore;
  private final MeterRegistry meterRegistry;
  private final WorkspaceLockService workspaceLockService;
  private final WorkspaceRestoreService workspaceRestoreService;
  private final TierEnforcementService tierEnforcementService;
  private final TierConfigRepository tierConfigRepo;
  private final PublicationAdmissionService publicationAdmissionService;
  private final BrownfieldHttpContractGuard brownfieldHttpContractGuard;
  private final DeploymentResources resources;

  @PostConstruct
  public void validatePrerequisites() {
    if (!props.enabled()) {
      log.info("Deployment tier disabled");
      return;
    }
    log.info(
        "Deployment tier enabled. GCP project: {}, region: {}",
        props.gcpProject(),
        props.gcpRegion());

    // Docker
    try {
      var result =
          CloudRunProcess.runBounded(
              new ProcessBuilder("docker", "info").redirectErrorStream(true),
              java.time.Duration.ofSeconds(20));
      if (result.finished() && result.exitCode() == 0) log.info("✓ Docker available");
      else log.warn("✗ Docker probe failed or timed out — deploys will fail at build step");
    } catch (Exception e) {
      log.warn("✗ Docker not available — deploys will fail at build step");
    }

    if (Thread.currentThread().isInterrupted()) return;
    // gcloud
    try {
      var result =
          CloudRunProcess.runGcloudSeparate(
              new ProcessBuilder(
                  "gcloud", "auth", "list", "--filter=status:ACTIVE", "--format=value(account)"),
              java.time.Duration.ofSeconds(20));
      String account =
          result.finished() && result.exitCode() == 0 ? firstGcloudValue(result.stdout()) : "";
      if (!account.isBlank()) {
        log.info("✓ GCP auth: {}", account);
      } else {
        log.warn("✗ No active GCP account — deploys will fail at push step");
      }
    } catch (Exception e) {
      log.warn("✗ gcloud not available — deploys will fail");
    }
  }

  private static String firstGcloudValue(String output) {
    return output
        .lines()
        .map(String::trim)
        .filter(line -> !line.isBlank())
        .filter(line -> !line.startsWith("WARNING"))
        .filter(line -> !line.startsWith("ERROR"))
        .findFirst()
        .orElse("");
  }

  public boolean isEnabled() {
    return props.enabled();
  }

  /**
   * Deploy a completed run. Returns immediately with PENDING deployment. Actual pipeline runs async
   * on a virtual thread.
   */
  public Deployment deploy(
      String runId, RunRepo.RepoMode repoMode, String repoUrl, String repoName) {

    // Guard: run must be COMPLETE
    PipelineRun run =
        stateStore
            .findRun(runId)
            .orElseThrow(() -> new IllegalArgumentException("Run not found: " + runId));
    if (!"COMPLETE".equals(run.getStatus())) {
      throw new IllegalStateException(
          "Can only deploy COMPLETE runs. Current status: " + run.getStatus());
    }

    // Guard: tier-based deployment limit
    String userId = run.getCreatedByUserId();
    if (userId != null) {
      String tier = tierEnforcementService.resolveUserTier(userId);
      int maxDeploys = tierConfigRepo.findById(tier).map(TierConfig::getMaxDeployments).orElse(0);
      if (maxDeploys == 0) {
        throw new IllegalStateException(
            "Deployments are not available on the " + tier + " plan. Upgrade to deploy.");
      }
      if (maxDeploys > 0) { // -1 = unlimited
        long currentDeploys = deploymentRepo.countActiveByUserId(userId);
        if (currentDeploys >= maxDeploys) {
          throw new IllegalStateException(
              "Deployment limit reached ("
                  + currentDeploys
                  + "/"
                  + maxDeploys
                  + " for "
                  + tier
                  + " tier). Upgrade your plan or delete old deployments.");
        }
      }
    }

    // Guard: no concurrent deploy for same run
    int active = deploymentRepo.countActiveByRunId(runId);
    if (active > 0) {
      throw new IllegalStateException(
          "Deploy already in progress for run "
              + runId.substring(0, 8)
              + ". Wait for it to complete or fail before redeploying.");
    }

    // Ensure workspace is available (restore from GCS if archived)
    try {
      workspaceRestoreService.ensureWorkspaceAvailable(runId);
    } catch (Exception e) {
      return createFailed(runId, "Workspace not available: " + e.getMessage());
    }

    // Resolve workspace path
    Path workspacePath = resolveWorkspace(runId);
    PublicationAdmissionService.Admission publicationAdmission =
        publicationAdmissionService.assertEligible(run);
    boolean publicationLeaseHandedOff = false;
    try {
      // Permanent deployment is publication. Re-run the protected-contract comparison after
      // workspace restore and before Dockerfile generation, persistence, registry or Cloud Run side
      // effects. This mirrors the SCM boundary and prevents green worker-authored tests from
      // deploying a replacement-only brownfield route.
      boolean brownfield =
          "EXISTING".equalsIgnoreCase(String.valueOf(run.getRepoMode()))
              || StringUtils.hasText(run.getSelectedRepoIds())
              || brownfieldHttpContractGuard.hasBaseline(runId);
      if (brownfield) {
        brownfieldHttpContractGuard.assertCompatible(runId);
      }

      // Detect strategy + generate Dockerfile (or use existing)
      DeploymentStrategy strategy;
      try {
        strategy = dockerfileGenerator.detectAndGenerate(workspacePath);
      } catch (Exception e) {
        return createFailed(runId, "Strategy detection failed: " + e.getMessage());
      }
      try {
        publicationAdmissionService.assertWorkspaceGenerationUnchanged(run, publicationAdmission);
      } catch (RuntimeException stalePreparation) {
        return createFailed(
            runId,
            "Publication preparation changed the admitted workspace: "
                + stalePreparation.getMessage());
      }

      // Determine version number and service name
      int versionNum = deploymentRepo.countByRunId(runId) + 1;
      String runId8 = runId.substring(0, 8);
      String versionTag = runId8 + "-v" + versionNum;
      String serviceName = "demo-" + runId8;

      // Create deployment record (PENDING)
      Deployment deployment =
          Deployment.create(
              runId,
              versionTag,
              strategy.type(),
              artifactRegistry.fullImageUri(versionTag),
              serviceName,
              props.gcpProject(),
              props.gcpRegion(),
              props.ttlDays());
      deployment.setDockerfilePath(workspacePath.resolve("Dockerfile").toString());
      resources.register(deployment);

      // SSE: deployment started
      sseBroadcaster.emit(runId, RunEvent.deployStarted(runId, versionTag, strategy.type().name()));

      // Run async pipeline on virtual thread with context propagation for tracing
      var snapshot = ContextSnapshotFactory.builder().build().captureAll();
      Thread.ofVirtual()
          .name("deploy-" + runId.substring(0, 8))
          .start(
              snapshot.wrap(
                  () -> {
                    try (publicationAdmission) {
                      publicationAdmission.assertOwned();
                      executeDeployPipeline(
                          deployment,
                          run,
                          workspacePath,
                          repoMode,
                          repoUrl,
                          repoName,
                          publicationAdmission);
                    }
                  }));
      publicationLeaseHandedOff = true;

      return deployment;
    } finally {
      if (!publicationLeaseHandedOff) publicationAdmission.close();
    }
  }

  private void executeDeployPipeline(
      Deployment deployment,
      PipelineRun run,
      Path workspacePath,
      RunRepo.RepoMode repoMode,
      String repoUrl,
      String repoName,
      PublicationAdmissionService.Admission publicationAdmission) {
    Metrics.ACTIVE_DEPLOYS.incrementAndGet();
    Counter.builder(DEPLOY_TOTAL).register(meterRegistry).increment();
    java.time.Instant deployStart = java.time.Instant.now();
    java.time.Instant buildPhaseStart = null;
    java.time.Instant healthCheckStart = null;
    String pushedImageTag = null; // track for cleanup on failure

    // Acquire workspace lock to prevent concurrent preview/deploy
    var lock = workspaceLockService.getLock(deployment.getRunId());
    boolean locked = false;
    try {
      locked = lock.tryLock(10, java.util.concurrent.TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    if (!locked) {
      deployment.markFailed("Workspace locked by another operation (preview in progress?)");
      deploymentRepo.save(deployment);
      sseBroadcaster.emit(
          deployment.getRunId(),
          RunEvent.deployFailed(
              deployment.getRunId(), deployment.getVersionTag(), "Workspace locked"));
      Metrics.ACTIVE_DEPLOYS.decrementAndGet();
      return;
    }

    try {
      // Phase 1: GitHub (optional)
      publicationAdmission.assertOwned();
      RunRepo repo = handleGitHub(deployment, run, workspacePath, repoMode, repoUrl, repoName);
      deployment.setRunRepoId(repo.getId());
      deploymentRepo.save(deployment);

      buildPhaseStart = java.time.Instant.now();
      deployment.setStatus(DeployStatus.BUILDING);
      deploymentRepo.save(deployment);
      sseBroadcaster.emit(
          deployment.getRunId(),
          RunEvent.deployBuilding(deployment.getRunId(), deployment.getVersionTag()));

      ArtifactRegistryClient.BuildResult buildResult =
          artifactRegistry.buildImage(workspacePath, deployment.getVersionTag());
      deployment.setBuildLog(buildResult.buildLog());
      deploymentRepo.save(deployment);

      // Phase 3: Push to Artifact Registry
      deployment.setStatus(DeployStatus.PUSHING);
      deploymentRepo.save(deployment);
      sseBroadcaster.emit(
          deployment.getRunId(),
          RunEvent.deployPushing(deployment.getRunId(), deployment.getVersionTag()));

      publicationAdmission.assertOwned();
      artifactRegistry.pushImage(buildResult.imageTag());
      pushedImageTag = buildResult.imageTag();

      // Phase 4: Deploy to Cloud Run
      deployment.setStatus(DeployStatus.DEPLOYING);
      deploymentRepo.save(deployment);

      publicationAdmission.assertOwned();
      CloudRunClient.DeployResult deployResult =
          cloudRun.deploy(deployment.getServiceName(), deployment.getImageUri());

      // 6.6: Validate service URL before proceeding
      if (deployResult.serviceUrl() == null || deployResult.serviceUrl().isBlank()) {
        throw new IOException(
            "Cloud Run returned no service URL for "
                + deployment.getServiceName()
                + ". Deploy may have succeeded but URL extraction failed.");
      }

      // Record build duration (phases 2-4)
      if (buildPhaseStart != null) {
        Timer.builder(DEPLOY_BUILD_DURATION)
            .register(meterRegistry)
            .record(java.time.Duration.between(buildPhaseStart, java.time.Instant.now()));
      }

      // Phase 5: Health check (status set BEFORE check, not LIVE)
      healthCheckStart = java.time.Instant.now();
      deployment.setStatus(DeployStatus.HEALTH_CHECK);
      deploymentRepo.save(deployment);

      if (!cloudRun.healthCheck(deployResult.serviceUrl())) {
        throw new IOException(
            "Post-deploy health check failed — service did not return 2xx at "
                + deployResult.serviceUrl());
      }

      // Success — only now mark LIVE
      deployment.markLive(deployResult.serviceUrl(), deployResult.revisionName());
      deploymentRepo.save(deployment);

      sseBroadcaster.emit(
          deployment.getRunId(),
          RunEvent.deployLive(
              deployment.getRunId(), deployment.getVersionTag(), deployResult.serviceUrl()));

      // Record health check duration
      if (healthCheckStart != null) {
        Timer.builder(DEPLOY_HEALTH_CHECK_DURATION)
            .register(meterRegistry)
            .record(java.time.Duration.between(healthCheckStart, java.time.Instant.now()));
      }
      // Record total deploy duration
      Timer.builder(DEPLOY_DURATION)
          .register(meterRegistry)
          .record(java.time.Duration.between(deployStart, java.time.Instant.now()));

      log.info(
          "Deployment LIVE: {} → {} (revision: {})",
          deployment.getVersionTag(),
          deployResult.serviceUrl(),
          deployResult.revisionName());

    } catch (Exception e) {
      log.error("Deployment failed: {}", deployment.getVersionTag(), e);
      Counter.builder(DEPLOY_FAILURES)
          .tag("reason", e.getClass().getSimpleName())
          .register(meterRegistry)
          .increment();
      deployment.markFailed(e.getMessage());
      deploymentRepo.save(deployment);
      sseBroadcaster.emit(
          deployment.getRunId(),
          RunEvent.deployFailed(deployment.getRunId(), deployment.getVersionTag(), e.getMessage()));

      // 6.3: Clean up pushed image if deploy/health-check failed
      if (pushedImageTag != null) {
        try {
          log.info("Cleaning up AR image after deploy failure: {}", deployment.getImageUri());
          cloudRun.deleteImage(deployment.getImageUri());
        } catch (Exception cleanupEx) {
          log.warn(
              "Failed to cleanup image {} after deploy failure: {}",
              deployment.getImageUri(),
              cleanupEx.getMessage());
        }
      }
    } finally {
      lock.unlock();
      Metrics.ACTIVE_DEPLOYS.decrementAndGet();
    }
  }

  private RunRepo handleGitHub(
      Deployment deployment,
      PipelineRun run,
      Path workspacePath,
      RunRepo.RepoMode repoMode,
      String repoUrl,
      String repoName)
      throws IOException {
    return switch (repoMode) {
      case NEW -> {
        String name =
            (repoName != null && !repoName.isBlank())
                ? repoName
                : "demo-" + run.getRunId().substring(0, 8);
        yield gitHubService.createAndPush(run.getRunId(), name, workspacePath, run.getGithubPat());
      }
      case EXISTING ->
          gitHubService.pushToExisting(run.getRunId(), repoUrl, workspacePath, run.getGithubPat());
      case NONE -> gitHubService.skipGitHub(run.getRunId());
    };
  }

  /**
   * Rollback to a previous deployment's revision. Routes 100% of traffic to the specified revision
   * — instant, no rebuild.
   */
  public void rollback(String deploymentId) throws IOException, InterruptedException {
    Deployment target =
        deploymentRepo
            .findById(deploymentId)
            .orElseThrow(
                () -> new IllegalArgumentException("Deployment not found: " + deploymentId));

    if (target.getRevisionName() == null) {
      throw new IllegalStateException(
          "No revision name recorded for deployment " + deploymentId + " — cannot rollback");
    }

    resources.rollback(target);
    log.info("Rolled back to deployment {} revision {}", deploymentId, target.getRevisionName());
  }

  /**
   * Manual deletion of a live deployment.
   *
   * <p>RR-1399: propagates a cloud-cleanup failure so the caller can report it truthfully. The
   * prior path swallowed every provider error, marked the row FAILED and returned normally, so the
   * API answered 204 and the UI said "Done" while a billable Cloud Run service/image remained
   * alive.
   *
   * @throws DeploymentCleanupException when the underlying cloud resources could not be removed
   */
  public void deleteDeployment(String deploymentId) {
    Deployment d =
        deploymentRepo
            .findById(deploymentId)
            .orElseThrow(
                () -> new IllegalArgumentException("Deployment not found: " + deploymentId));
    if (!cleanupDeployment(d, "manual")) {
      throw new DeploymentCleanupException(
          "Cloud cleanup failed for deployment "
              + deploymentId
              + "; the resources may still exist and continue to bill. Retry the deletion.");
    }
  }

  /** Signals that a deployment's cloud resources could not be removed (RR-1399). */
  public static class DeploymentCleanupException extends RuntimeException {
    public DeploymentCleanupException(String message) {
      super(message);
    }
  }

  /**
   * Shared cleanup logic — used by both TTL job and manual deletion.
   *
   * @return true on successful or already completed cleanup. A failed resource stage retains
   *     CLEANING_UP for the scheduler. Manual callers receive a failure.
   */
  boolean cleanupDeployment(Deployment d, String reason) {
    try {
      if (!resources.request(d, "ttl_expired".equals(reason))) return true;
      resources.settleService(d);
      if (!resources.settleImage(d)) return true;
    } catch (Exception failure) {
      if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
      log.error("Cleanup remains unresolved for {}", d.getId(), failure);
      return false;
    }
    try {
      sseBroadcaster.emit(
          d.getRunId(), RunEvent.deployDeleted(d.getRunId(), d.getVersionTag(), reason));
    } catch (RuntimeException failure) {
      log.warn("Deployment deleted but event delivery failed for {}", d.getId(), failure);
    }
    return true;
  }

  private Deployment createFailed(String runId, String error) {
    Deployment d = new Deployment();
    d.setId(UUID.randomUUID().toString());
    d.setRunId(runId);
    d.setVersionTag("failed");
    // RR-1395 — the strategy column is NOT NULL; a pre-strategy failure (workspace unavailable /
    // detection error) used to persist null and turn a recoverable FAILED record into a 500. Use
    // the
    // explicit UNKNOWN strategy so the failure row is schema-valid and durable.
    d.setStrategy(Deployment.DeployStrategy.UNKNOWN);
    d.setImageUri("");
    d.setServiceName("");
    d.setStatus(DeployStatus.FAILED);
    d.setGcpProject(props.gcpProject());
    d.setGcpRegion(props.gcpRegion());
    d.setTtlExpiresAt(java.time.Instant.now().plus(props.ttlDays(), ChronoUnit.DAYS).toString());
    d.setCreatedAt(java.time.Instant.now().toString());
    d.markFailed(error);
    return deploymentRepo.save(d);
  }

  private Path resolveWorkspace(String runId) {
    return Path.of(agentProps.getWorkspace(), runId);
  }
}
