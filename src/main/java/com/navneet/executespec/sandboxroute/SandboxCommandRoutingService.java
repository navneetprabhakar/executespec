package com.navneet.executespec.sandboxroute;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import com.navneet.executespec.config.featureflag.FeatureFlagService;
import com.navneet.executespec.sandbox.RunSandbox;
import com.navneet.executespec.sandbox.RunSandboxLifecycleService;
import com.navneet.executespec.sandbox.RunSandboxRuntimeDispatcher;
import com.navneet.executespec.sandbox.RunSandboxStore;
import com.navneet.executespec.sandbox.SandboxCommandJournalStore;
import com.navneet.executespec.sandbox.SandboxExecRequest;
import com.navneet.executespec.sandbox.SandboxExecResult;
import com.navneet.executespec.sandbox.SandboxNetworkPolicy;
import com.navneet.executespec.sandbox.SandboxProperties;
import com.navneet.executespec.sandbox.SandboxRuntimeSpec;
import com.navneet.executespec.sandbox.SandboxSecretPolicy;
import com.navneet.executespec.sandbox.SandboxState;
import com.navneet.executespec.state.entity.PipelineRun;
import com.navneet.executespec.state.repository.PipelineRunRepository;
import com.navneet.executespec.workspacegeneration.WorkspaceGenerationDispatchAuthority;

import org.springframework.stereotype.Service;

import lombok.extern.slf4j.Slf4j;

/**
 * Routes a build, test or lint command into this run's sandbox instead of onto the application host
 * (RR-119, RR-282, RR-1674).
 *
 * <p>The seam it drives is {@code sandbox/} (RR-1694). This class is the caller-side adapter: it
 * resolves the run's sandbox, keeps this JVM's lease on it, and hands one argument vector to {@link
 * RunSandboxRuntimeDispatcher#exec}. It executes nothing itself and it never falls back to host
 * execution.
 *
 * <h2>The one rule</h2>
 *
 * <p>{@link #routingEnabled()} is the ONLY question a caller may ask before choosing a path. When
 * it answers false the caller keeps its existing host behaviour byte-for-byte; when it answers true
 * the caller must use {@link #execute} and must surface {@link SandboxExecResult#unexecuted()} as a
 * typed failure. "The sandbox could not run this" is never licence to run it on the host — that is
 * the entire point of the containment, and {@link SandboxExecResult} models unavailability as a
 * value precisely so a {@code catch} cannot quietly restore the defect.
 *
 * <h2>Lease handling</h2>
 *
 * <p>A run issues many commands (per-task build smokes, the reviewer's final build, the workspace
 * test run). Acquiring a fresh lease per command would fail on the second one, because the first
 * lease is still live. This class therefore caches the lease it won per sandbox and heartbeats it
 * before reuse; a heartbeat that fails means another JVM took over, and the next call re-acquires
 * or reports unavailable. The lease it requests is at least as long as the command's own timeout,
 * so an ordinary long build does not lapse mid-command.
 *
 * <h2>Run-workspace admission (RR-1703)</h2>
 *
 * <p>A run workspace lives under {@code agent.workspace/<runId>}, not under {@code
 * executespec.sandbox.workspace-root/<sandboxId>}, so the RR-821 mount rule used to refuse every
 * real run and make every routed command {@link SandboxExecResult.Status#UNAVAILABLE}. That blocker
 * is closed: {@code ContainerStrictV1Runtime} now DERIVES the writable mount source from the
 * sandbox's own immutable run id ({@code agent.workspace/<runId>}) and proves it through {@code
 * security/SafeWorkspacePath} before binding it — a sandbox for run A can only ever mount run A's
 * own workspace. The mount source is never a value this service or any tool passes in; the {@code
 * workspaceRoot} argument below is used only to build the spec's container-path mapping.
 */
@Service
@Slf4j
public class SandboxCommandRoutingService {

  /**
   * Operator acknowledgement that the configured digest-pinned image contains the build/test
   * toolchains needed by generated projects. This is deliberately separate from lifecycle and
   * dispatch: the generic Debian default image is containment-capable but not execution-ready.
   */
  public static final String FLAG_TOOLCHAIN_READINESS =
      "sandbox.runtime.toolchain-readiness.enabled";

  /** Fallback wall-clock when a caller supplies no usable timeout. */
  static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(10);

  /** Extra lease headroom over the command's own timeout. */
  private static final Duration LEASE_HEADROOM = Duration.ofMinutes(2);

  /** Where the run workspace is mounted inside the sandbox. */
  public static final String CONTAINER_WORKDIR = "/workspace";

  /** Above this many cached leases, lapsed entries are swept. */
  private static final int MAX_CACHED_LEASES = 256;

  /** Per-process owner identity; PID alone can be reused after a restart. */
  private static final String OWNER =
      "jvm:" + ProcessHandle.current().pid() + ":" + UUID.randomUUID();

  private final RunSandboxLifecycleService lifecycle;
  private final RunSandboxRuntimeDispatcher dispatcher;
  private final RunSandboxStore store;
  private final SandboxProperties properties;
  private final FeatureFlagService featureFlags;
  private final PipelineRunRepository pipelineRuns;
  private final VerificationSandboxRoutingService verificationRouter;

  private final Map<UUID, RunSandbox.Lease> heldLeases = new ConcurrentHashMap<>();

  public SandboxCommandRoutingService(
      RunSandboxLifecycleService lifecycle,
      RunSandboxRuntimeDispatcher dispatcher,
      RunSandboxStore store,
      SandboxProperties properties,
      FeatureFlagService featureFlags,
      PipelineRunRepository pipelineRuns,
      SandboxCommandJournalStore commandJournal) {
    this.lifecycle = lifecycle;
    this.dispatcher = dispatcher;
    this.store = store;
    this.properties = properties;
    this.featureFlags = featureFlags;
    this.pipelineRuns = pipelineRuns;
    this.verificationRouter =
        new VerificationSandboxRoutingService(
            lifecycle, dispatcher, store, properties, pipelineRuns, commandJournal);
  }

  /**
   * Whether build/test/lint execution must be routed into a sandbox right now.
   *
   * <p>Both flags are required and both are seeded false. Lifecycle admits the sandbox; dispatch
   * admits the command. With either off this returns false and every caller keeps its pre-existing
   * host path unchanged.
   */
  public boolean routingEnabled() {
    // Intent selects the route; failed readiness must never select a legacy host path.
    return featureFlags.isEnabled(RunSandboxLifecycleService.FLAG_LIFECYCLE)
        && dispatcher.dispatchEnabled();
  }

  /**
   * The complete fail-closed admission decision used by command callers and capability reporting.
   *
   * <p>A strict-runtime flag is not proof that a usable runtime exists. We also require an
   * explicitly verified toolchain image, a digest pin, and a currently available strict runtime.
   * This prevents an accidental three-flag flip from advertising isolation while commands either
   * fail immediately or drift to an unreviewed mutable image.
   */
  public Readiness readiness() {
    boolean lifecycleEnabled = featureFlags.isEnabled(RunSandboxLifecycleService.FLAG_LIFECYCLE);
    boolean dispatchEnabled = dispatcher.dispatchEnabled();
    boolean strictContainerEnabled =
        featureFlags.isEnabled(RunSandboxRuntimeDispatcher.FLAG_CONTAINER_STRICT_V1);
    boolean toolchainReady = featureFlags.isEnabled(FLAG_TOOLCHAIN_READINESS);
    String image = properties.getImage();
    boolean imageDigestPinned = image != null && image.matches("(?i)^.+@sha256:[0-9a-f]{64}$");
    boolean runtimeAvailable =
        lifecycleEnabled
            && dispatchEnabled
            && strictContainerEnabled
            && toolchainReady
            && imageDigestPinned
            && dispatcher.selectedProfile()
                == com.navneet.executespec.sandbox.SandboxIsolationProfile.CONTAINER_STRICT_V1;
    boolean enabled =
        lifecycleEnabled
            && dispatchEnabled
            && strictContainerEnabled
            && toolchainReady
            && imageDigestPinned
            && runtimeAvailable;
    String reason;
    if (enabled) {
      reason = "strict sandbox runtime and digest-pinned toolchain image are ready";
    } else if (!toolchainReady) {
      reason = FLAG_TOOLCHAIN_READINESS + " is off";
    } else if (!imageDigestPinned) {
      reason = "sandbox image is not pinned by sha256 digest";
    } else if (!runtimeAvailable) {
      reason = "strict sandbox runtime is unavailable";
    } else {
      reason = "one or more sandbox execution gates are off";
    }
    return new Readiness(
        enabled,
        lifecycleEnabled,
        dispatchEnabled,
        strictContainerEnabled,
        toolchainReady,
        imageDigestPinned,
        runtimeAvailable,
        reason);
  }

  /** Immutable image identity included in higher-level executable-proof receipts. */
  public String runtimeImageIdentity() {
    return properties.getImage();
  }

  public record Readiness(
      boolean enabled,
      boolean lifecycleEnabled,
      boolean dispatchEnabled,
      boolean strictContainerEnabled,
      boolean toolchainReady,
      boolean imageDigestPinned,
      boolean runtimeAvailable,
      String reason) {}

  /**
   * Runs one argument vector inside the sandbox belonging to {@code runId}.
   *
   * <p>Never throws for an ordinary failure and never executes on the host. Anything that prevents
   * the sandbox from running the command — routing switched off mid-flight, no run scope, no
   * workspace, a lost lease, a refused mount, an absent container engine — comes back as {@link
   * SandboxExecResult.Status#UNAVAILABLE} or {@link SandboxExecResult.Status#REFUSED}, both of
   * which report {@link SandboxExecResult#unexecuted()}.
   *
   * @param runId the run whose sandbox executes this; required, because a sandbox has an
   *     accountable owner and a scope
   * @param workspaceRoot the host workspace to expose at {@value #CONTAINER_WORKDIR}
   * @param argv the command as a vector; a shell is reachable only by naming it explicitly
   * @param timeout wall-clock ceiling, clamped to {@link SandboxExecRequest#MAX_TIMEOUT}
   */
  public SandboxExecResult execute(
      String runId, Path workspaceRoot, List<String> argv, Duration timeout) {
    if (!readiness().enabled()) {
      // Defensive: a caller that reached here without asking must still not touch the host.
      return SandboxExecResult.unavailable("sandbox routing is off; nothing was executed");
    }
    if (runId == null || runId.isBlank()) {
      return SandboxExecResult.unavailable(
          "no run scope for this command; refusing to execute outside a sandbox");
    }
    if (workspaceRoot == null || !workspaceRoot.isAbsolute()) {
      return SandboxExecResult.unavailable("no absolute workspace root for run " + runId);
    }
    if (argv == null || argv.isEmpty()) {
      return SandboxExecResult.unavailable("refusing to execute an empty command vector");
    }

    Duration bounded = clamp(timeout);
    try {
      SandboxRuntimeSpec spec = specFor(workspaceRoot, bounded);
      RunSandbox sandbox = resolveSandbox(runId, spec);
      RunSandbox.Lease lease = leaseFor(sandbox, bounded);
      if (lease == null) {
        return SandboxExecResult.unavailable(
            "sandbox " + sandbox.id() + " is owned by another runtime");
      }
      RunSandbox current = store.get(sandbox.id()).orElse(sandbox);
      if (current.state() == SandboxState.REQUESTED
          || current.state() == SandboxState.PROVISIONING) {
        current = dispatcher.provision(current, lease, spec);
      }
      SandboxExecResult result =
          dispatcher.exec(current, lease, new SandboxExecRequest(argv, CONTAINER_WORKDIR, bounded));
      if (result.status() == SandboxExecResult.Status.TIMED_OUT) {
        try {
          dispatcher.failAndRelease(
              current, lease, "COMMAND_TIMEOUT", "sandbox command exceeded " + bounded);
        } catch (RuntimeException cleanupFailure) {
          log.error(
              "timed-out sandbox {} could not be torn down immediately",
              current.id(),
              cleanupFailure);
        } finally {
          heldLeases.remove(current.id());
        }
      } else if (store.cancellationRequested(lease)) {
        try {
          dispatcher.release(current, lease, SandboxState.CANCELLED);
        } catch (RuntimeException cleanupFailure) {
          log.error(
              "cancelled sandbox {} could not be torn down immediately",
              current.id(),
              cleanupFailure);
        } finally {
          heldLeases.remove(current.id());
        }
      }
      return result;
    } catch (RuntimeException failure) {
      // Logged, not swallowed: the caller still receives an explicit "did not execute" status and
      // must fail closed on it. Converting this to a host run is the defect being closed.
      log.error("sandbox routing failed for run {}; command was NOT executed", runId, failure);
      return SandboxExecResult.unavailable(
          "sandbox unavailable for run " + runId + ": " + failure.getMessage());
    }
  }

  /** Convenience for the callers whose command is genuinely a shell script. */
  public SandboxExecResult executeShell(
      String runId, Path workspaceRoot, String script, Duration timeout) {
    return execute(
        runId, workspaceRoot, List.of("sh", "-c", script == null ? "" : script), timeout);
  }

  /**
   * Admits a physically separate sandbox for one exact-generation verification phase.
   *
   * <p>The workspace is derived from the new sandbox id under the sandbox-owned root. It is not a
   * caller path and it is never the canonical {@code agent.workspace/<runId>} mount.
   */
  public VerificationSandboxAuthority openVerification(
      String runId, String generation, WorkspaceGenerationDispatchAuthority.Phase phase) {
    return openVerification(runId, null, generation, phase);
  }

  public VerificationSandboxAuthority openVerification(
      String runId,
      UUID attemptId,
      String generation,
      WorkspaceGenerationDispatchAuthority.Phase phase) {
    if (!readiness().enabled()) {
      throw new VerificationSandboxException("VERIFICATION_SANDBOX_NOT_READY");
    }
    return verificationRouter.open(runId, attemptId, generation, phase);
  }

  /** Activates execution only after the materializer proved the copied generation. */
  public void activateVerification(
      VerificationSandboxAuthority authority, String materializedGeneration) {
    verificationRouter.activate(authority, materializedGeneration);
  }

  /** Executes only through the exact live verification capability; never through the RUN route. */
  public SandboxExecResult executeVerificationShell(
      VerificationSandboxAuthority authority, String script, Duration timeout) {
    return executeVerification(
        authority, List.of("sh", "-c", script == null ? "" : script), timeout);
  }

  /**
   * Executes one argument vector through the exact live verification capability.
   *
   * <p>This is the universal non-worker BUILD command seam. Callers must not reconstruct scope from
   * {@code runId} or trust a workspace path: the opaque capability selects the separately admitted
   * VERIFICATION runtime and its fixed sandbox-owned mount. Missing, stale or wrong-purpose
   * authority is refused and never falls through to the ordinary RUN route or the host.
   */
  public SandboxExecResult executeVerification(
      VerificationSandboxAuthority authority, List<String> argv, Duration timeout) {
    return verificationRouter.execute(authority, argv, timeout);
  }

  public void renewVerificationSessions() {
    verificationRouter.renewSessions();
  }

  /** Releases the physical runtime before its owned disposable workspace is deleted. */
  public void closeVerification(VerificationSandboxAuthority authority) {
    verificationRouter.close(authority);
  }

  /** Immutable physical receipts produced so far by this exact live verification capability. */
  public List<UUID> verificationCommandReceiptIds(VerificationSandboxAuthority authority) {
    return verificationRouter.commandReceiptIds(authority);
  }

  /**
   * Merged stdout/stderr, matching what the host paths returned via {@code redirectErrorStream}.
   */
  public static String combinedOutput(SandboxExecResult result) {
    String out = result.stdout() == null ? "" : result.stdout();
    String err = result.stderr() == null ? "" : result.stderr();
    if (err.isEmpty()) {
      return out;
    }
    return out.isEmpty() ? err : out + "\n" + err;
  }

  /**
   * Tears down the active sandbox for a terminal pipeline run.
   *
   * <p>Event listeners call this on the fast path; a scheduled durable sweep calls it when an event
   * was missed or the run was cancelled directly. Teardown is deliberately independent of all three
   * admission/dispatch flags.
   */
  public Optional<RunSandbox> releaseForTerminalRun(String runId) {
    Optional<PipelineRun> run = pipelineRuns.findById(runId);
    Optional<RunSandbox> active = store.findActiveForRun(runId);
    if (run.isEmpty() || active.isEmpty() || !terminal(run.get().getStatus())) {
      return Optional.empty();
    }
    SandboxState terminal =
        "CANCELLED".equalsIgnoreCase(run.get().getStatus())
            ? SandboxState.CANCELLED
            : SandboxState.TERMINATED;
    return release(active.get(), terminal);
  }

  /** Durable fallback sweep for terminal runs whose event-driven teardown was missed. */
  public int releaseTerminalRuns(int limit) {
    return releaseTerminalRuns(limit, ignored -> false);
  }

  /**
   * Durable fallback sweep with a bounded retention predicate for post-run work that may still
   * issue commands.
   */
  public int releaseTerminalRuns(int limit, java.util.function.Predicate<String> retainRun) {
    int released = 0;
    for (RunSandbox sandbox : store.terminalRunCandidates(Math.max(1, limit))) {
      if (retainRun != null && retainRun.test(sandbox.runId())) {
        continue;
      }
      if (releaseForTerminalRun(sandbox.runId()).isPresent()) {
        released++;
      }
    }
    return released;
  }

  private Optional<RunSandbox> release(RunSandbox sandbox, SandboxState terminal) {
    RunSandbox.Lease lease = heldLeases.get(sandbox.id());
    if (lease == null || !store.heartbeat(lease, properties.getLeaseDuration())) {
      heldLeases.remove(sandbox.id());
      lease = store.tryAcquire(sandbox.id(), OWNER, properties.getLeaseDuration()).orElse(null);
    }
    if (lease == null) {
      if (terminal == SandboxState.CANCELLED) {
        lifecycle.cancel(sandbox.id());
      }
      return Optional.empty();
    }
    try {
      RunSandbox current = store.get(sandbox.id()).orElse(sandbox);
      return Optional.of(dispatcher.release(current, lease, terminal));
    } finally {
      heldLeases.remove(sandbox.id());
    }
  }

  private RunSandbox resolveSandbox(String runId, SandboxRuntimeSpec spec) {
    Optional<RunSandbox> active = store.findActiveForRun(runId);
    if (active.isPresent()) {
      return active.get();
    }
    PipelineRun run = requireAdmissibleRun(runId);
    return lifecycle.create(
        new RunSandboxLifecycleService.SandboxAdmission(
            runId,
            run.getProjectId(),
            null,
            run.getCreatedByUserId(),
            run.getOrgId(),
            "run:" + runId,
            "[]",
            "run-exec:" + runId + ":" + spec.configDigest()),
        spec);
  }

  private PipelineRun requireAdmissibleRun(String runId) {
    PipelineRun run =
        pipelineRuns
            .findById(runId)
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "run " + runId + " has no persisted row; cannot admit a sandbox for it"));
    if (terminal(run.getStatus())) {
      throw new IllegalStateException(
          "run " + runId + " is already terminal; refusing to create a late sandbox");
    }
    if (run.getCreatedByUserId() == null || run.getOrgId() == null) {
      throw new IllegalStateException("run " + runId + " has no owner/org; cannot admit a sandbox");
    }
    return run;
  }

  public static class VerificationSandboxException extends RuntimeException {
    public VerificationSandboxException(String message) {
      super(message);
    }

    public VerificationSandboxException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * The live lease this JVM holds for the sandbox, re-acquiring when it lapsed and returning null
   * when another runtime owns it.
   */
  private RunSandbox.Lease leaseFor(RunSandbox sandbox, Duration commandTimeout) {
    Duration leaseDuration =
        max(properties.getLeaseDuration(), commandTimeout.plus(LEASE_HEADROOM));
    RunSandbox.Lease held = heldLeases.get(sandbox.id());
    if (held != null && store.heartbeat(held, leaseDuration)) {
      return held;
    }
    heldLeases.remove(sandbox.id());
    evictLapsedLeases();
    Optional<RunSandbox.Lease> acquired = store.tryAcquire(sandbox.id(), owner(), leaseDuration);
    acquired.ifPresent(lease -> heldLeases.put(sandbox.id(), lease));
    return acquired.orElse(null);
  }

  /**
   * Drops leases this JVM can no longer be holding. The cache is keyed by sandbox and a run's
   * sandbox is never revisited once it terminalises, so without this the map would grow for the
   * lifetime of the process.
   */
  private void evictLapsedLeases() {
    if (heldLeases.size() <= MAX_CACHED_LEASES) {
      return;
    }
    java.time.Instant now = java.time.Instant.now();
    heldLeases
        .values()
        .removeIf(lease -> lease.expiresAt() == null || lease.expiresAt().isBefore(now));
  }

  private SandboxRuntimeSpec specFor(Path workspaceRoot, Duration commandTimeout) {
    Duration wallClock = max(properties.getWallClock(), commandTimeout);
    return new SandboxRuntimeSpec(
        properties.getImage(),
        CONTAINER_WORKDIR,
        List.of(new SandboxRuntimeSpec.WritableMount(workspaceRoot.toString(), CONTAINER_WORKDIR)),
        new SandboxRuntimeSpec.SandboxRuntimeLimits(
            properties.getCpus(),
            properties.getMemoryBytes(),
            properties.getPids(),
            wallClock,
            properties.getTmpfsBytes()),
        SandboxNetworkPolicy.DENY_ALL,
        SandboxSecretPolicy.NO_HOST_SECRETS);
  }

  private static String owner() {
    return OWNER;
  }

  private static boolean terminal(String status) {
    if (status == null) {
      return false;
    }
    return switch (status.toUpperCase(java.util.Locale.ROOT)) {
      case "COMPLETE", "PARTIAL", "FAILED", "CANCELLED" -> true;
      default -> false;
    };
  }

  static Duration clamp(Duration timeout) {
    if (timeout == null || timeout.isZero() || timeout.isNegative()) {
      return DEFAULT_TIMEOUT;
    }
    return timeout.compareTo(SandboxExecRequest.MAX_TIMEOUT) > 0
        ? SandboxExecRequest.MAX_TIMEOUT
        : timeout;
  }

  private static Duration max(Duration a, Duration b) {
    return a.compareTo(b) >= 0 ? a : b;
  }
}
