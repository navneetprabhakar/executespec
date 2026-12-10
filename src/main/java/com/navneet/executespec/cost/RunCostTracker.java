package com.navneet.executespec.cost;

import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.concurrent.atomic.AtomicLong;

import com.navneet.executespec.pricing.ModelPricing;
import com.navneet.executespec.pricing.ModelPricingRepository;
import com.navneet.executespec.router.AgentTier;
import com.navneet.executespec.router.LlmProvider;
import com.navneet.executespec.router.ModelResolver;
import com.navneet.executespec.router.ResolvedModel;

import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * V2 per-run cost accumulator. Called by {@link com.navneet.executespec.agent.LlmRouter} after
 * every successful LLM dispatch, so the orchestrator and the {@code /cost} endpoint can surface
 * live spend without reading the V1 {@code agent_task} token columns.
 *
 * <p>Stores a single in-memory {@link Accumulator} per runId with input/output token totals and a
 * running USD cost computed against {@link ModelPricingRepository}. The tracker is deliberately
 * cache-aware only for providers that surface {@code cache_read_input_tokens} / {@code
 * cache_creation_input_tokens} in their response metadata (Anthropic); for others, those fields
 * stay zero and the pricing falls back to the flat input/output rates.
 *
 * <p>{@link #finalizeRun(String)} retains the same run/task populations for 24 hours after the last
 * late call, preventing asynchronous work from resetting spend floors. Scheduled cleanup removes
 * inactive terminal populations. The tracker is best-effort — lookups against a runId not seen
 * before return an empty snapshot rather than throwing.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class RunCostTracker {

  /**
   * Anthropic prompt-cache writes are billed at 1.25× the input rate (per
   * https://www.anthropic.com/news/prompt-caching). Other providers don't bill cache writes as a
   * separate line item, so this multiplier applies on Anthropic only and is a no-op for OpenAI /
   * Gemini (their `cacheWrite` is always 0).
   */
  private static final double CACHE_WRITE_MULTIPLIER = 1.25;

  private final ModelPricingRepository pricingRepo;
  private final ModelResolver modelResolver;

  // Per-task expected input/output token bands by complexity.
  //
  // 2026-08-05 (P2 route-templated-estimate fix) — the bands are anchored to the ACTUAL worker
  // tier budgets in harness/WorkerTierBudgetPolicy instead of the former P75-pessimistic
  // calibration (30k/200k/600k input), which stacked with HIGH_MULTIPLIER 3.0 to overshoot
  // observed single-task DeepSeek runs by 10-15x. Anchors:
  //   LOW    — warn threshold 10 iterations × ~1.2k avg input; output ≈ 0.75 × the 4,096
  //            per-call output cap.
  //   MEDIUM — warn threshold 16 iterations × ~4k avg input; output ≈ 1.5 × the 8,192 cap.
  //   HIGH   — warn threshold 24 iterations × ~6.5k avg input; output ≈ 2 × the 16,384 cap.
  // The stagnation-warn threshold is where a healthy task typically converges (the iteration CAP
  // is a runaway guard, not a norm). Tail runs (e.g. the 629k-input Calorie Tracker MEDIUM task)
  // are covered by the plan-scaled tail multiplier plus the credit-quantized hard-cap floor, not
  // by inflating every estimate to the tail.
  private static final int[] TOKENS_LOW = {12_000, 3_000}; // was 30k/4k
  private static final int[] TOKENS_MEDIUM = {64_000, 12_000}; // was 200k/15k
  private static final int[] TOKENS_HIGH = {160_000, 33_000}; // was 600k/40k

  // Planner + reviewer fixed overhead (input / output tokens per run).
  private static final int OVERHEAD_INPUT_TOKENS =
      40_000; // bumped 12k→40k (2026-04-19) after RN run showed
  private static final int OVERHEAD_OUTPUT_TOKENS = 5_000; // pre-plan estimate was 42% under actual

  // High-end multiplier CAP for the buffered estimate (retries, cache misses, escalations).
  // 2026-05-13 audit run 6024f510 (estimate $0.05-$0.09, actual $1.04, 12× miss) showed
  // real distributions have fat tails on multi-repo / reviewer-heavy specs. 2026-08-05: the
  // flat 3.0× on top of P75 bands was double conservatism and produced 10-15× overshoot on
  // single-task runs, so the tier-aware path now derives a PLAN-SCALED multiplier via
  // {@link #tailMultiplier} (small standalone plans ≈1.75×, multi-repo project plans grow
  // toward this cap). This constant remains the cap and the legacy estimateRun() multiplier.
  private static final double HIGH_MULTIPLIER = 3.0;

  /** Base of the plan-scaled tail multiplier — the minimum high/low spread for any plan. */
  private static final double TAIL_MULTIPLIER_BASE = 1.6;

  /**
   * Floor for the low estimate. A run always spends SOMETHING (at minimum the worker + terminal
   * assessment calls), so an unpriced route or degenerate plan must never produce a zero/negative
   * estimate that reads as "free" at the plan gate.
   */
  private static final double MIN_ESTIMATE_LOW_USD = 0.005;

  /** Buffered-midpoint inflator that drives credits + silent hard cap. Was 1.10. */
  private static final double BUFFERED_MULTIPLIER = 1.20;

  /** Credit multiplier — USD per credit. Matches V1's default (see AgentProperties.Cost). */
  private static final double USD_PER_CREDIT = 5.0;

  private final RunUsageRegistry<Accumulator> usageRegistry = new RunUsageRegistry<>();

  /** Retired run and task usage expires together after bounded late work has settled. */
  @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 3_600_000)
  void cleanTerminalUsage() {
    usageRegistry.cleanBefore(java.time.Instant.now().minus(java.time.Duration.ofHours(24)));
  }

  /** Records a single ChatResponse's token usage + cost against {@code runId}. */
  public CallUsage record(String runId, String provider, String model, ChatResponse response) {
    return record(runId, null, provider, model, response);
  }

  /**
   * Task-scoped variant — also accumulates into a per-task bucket keyed by {@code runId|taskId}.
   * {@code taskId} may be null for non-task calls (planner, reviewer); behaviour matches the legacy
   * two-arg variant.
   */
  public CallUsage record(
      String runId, String taskId, String provider, String model, ChatResponse response) {
    if (runId == null || response == null) return CallUsage.empty(provider, model);

    Usage usage = response.getMetadata() == null ? null : response.getMetadata().getUsage();
    if (!UsageAvailability.reported(response)) {
      // Router/native-client post-success handling persists unknown cost without retrying transport
      // or projecting a fabricated free managed-credit event.
      throw new IllegalStateException("Provider usage unavailable for cost projection");
    }
    long inTok = safeLong(usage.getPromptTokens());
    long outTok = usage == null ? 0 : safeLong(usage.getCompletionTokens());

    // 2026-05-04 — billing audit: Spring AI 1.1.4's AnthropicChatModel.getDefaultUsage
    // (decompiled) only sets inputTokens + outputTokens on DefaultUsage; cache fields
    // are NOT exposed via the generic Usage interface and NOT added to the metadata
    // map. The fix is to reach into DefaultUsage's `nativeUsage` field (set by Spring
    // AI's 4-arg constructor) which holds the original AnthropicApi$Usage record with
    // cacheCreationInputTokens() + cacheReadInputTokens() accessors.
    //
    // OpenAI + Gemini use our own native tool clients (OpenAiNativeToolClient,
    // GeminiNativeToolClient). Those now write their cache + thinking fields into the
    // ChatResponse metadata map under stable keys (see "Cache field convention" below);
    // we read them via readMetaLong.
    //
    // Cache field convention (used by all 3 providers):
    //   cache_read_input_tokens  → tokens read from cache (billed at provider's cache rate)
    //   cache_write_input_tokens → tokens written to cache (Anthropic 5-min: 125%; absent for
    // OpenAI/Gemini)
    //   thinking_tokens          → Gemini 2.5+ reasoning tokens (billed at output rate)
    long cacheWrite = readMetaLong(response, "cache_creation_input_tokens");
    long cacheRead = readMetaLong(response, "cache_read_input_tokens");
    if (cacheWrite == 0 && cacheRead == 0) {
      // Spring AI 1.1.4 path — try the typed Anthropic Usage via DefaultUsage.nativeUsage().
      Object nativeUsage = callUsageMethod0(usage, "getNativeUsage");
      if (nativeUsage != null) {
        cacheWrite = callUsageMethodLong(nativeUsage, "cacheCreationInputTokens");
        cacheRead = callUsageMethodLong(nativeUsage, "cacheReadInputTokens");
      }
    }
    // Final fallback — older Spring AI 1.0 versions where the typed Usage WAS exposed
    // directly without the nativeUsage indirection. Cheap; harmless if it returns 0.
    if ((cacheWrite == 0 && cacheRead == 0) && usage != null) {
      cacheWrite = callUsageMethodLong(usage, "cacheCreationInputTokens");
      cacheRead = callUsageMethodLong(usage, "cacheReadInputTokens");
    }
    // Gemini 2.5+ thinking tokens — Gemini bills these at the OUTPUT rate, so we add
    // them to outTok before pricing. Our native client surfaces them via this metadata
    // key; Anthropic + OpenAI don't have an equivalent, so the read returns 0.
    long thinkingTok = readMetaLong(response, "thinking_tokens");
    if (thinkingTok > 0) outTok += thinkingTok;
    // W0 (vix-leverage telemetry) — capture reasoning tokens as a first-class metric (previously
    // thinking_tokens was folded into outTok for pricing and lost as a separate signal). Gemini
    // surfaces `thinking_tokens` (separate from completion, added to outTok above); OpenAI o-series
    // /
    // DeepSeek reasoner surface `reasoning_tokens` (a SUBSET of completion — NOT re-added to
    // outTok).
    long reasoningTok = thinkingTok > 0 ? thinkingTok : readMetaLong(response, "reasoning_tokens");

    Double providerReportedCost = readMetaDouble(response, "provider_reported_cost_usd");
    double callCost =
        shouldUseProviderReportedCost(provider, providerReportedCost)
            ? providerReportedCost
            : priceCall(provider, model, inTok, outTok, cacheWrite, cacheRead);

    Accumulator acc = usageRegistry.recordRun(runId, Accumulator::new);
    acc.inputTokens.addAndGet(inTok);
    acc.outputTokens.addAndGet(outTok);
    acc.cacheWriteTokens.addAndGet(cacheWrite);
    acc.cacheReadTokens.addAndGet(cacheRead);
    acc.costMicros.addAndGet((long) Math.round(callCost * 1_000_000d));
    long callIndex = acc.calls.incrementAndGet();
    acc.reasoningTokens.addAndGet(reasoningTok);

    if (taskId != null && !taskId.isBlank()) {
      Accumulator taskAcc = usageRegistry.recordTask(runId, taskId, Accumulator::new);
      taskAcc.inputTokens.addAndGet(inTok);
      taskAcc.outputTokens.addAndGet(outTok);
      taskAcc.cacheWriteTokens.addAndGet(cacheWrite);
      taskAcc.cacheReadTokens.addAndGet(cacheRead);
      taskAcc.costMicros.addAndGet((long) Math.round(callCost * 1_000_000d));
      taskAcc.calls.incrementAndGet();
      taskAcc.reasoningTokens.addAndGet(reasoningTok);
    }

    // Per-call diagnostic so we can tell at-a-glance whether a provider is
    // under-reporting tokens. Look for zero in/out on OpenAI → usage parse issue;
    // big deltas between Anthropic and OpenAI on same spec → cache-write
    // accounting or model-intrinsic verbosity.
    if (log.isInfoEnabled()) {
      log.info(
          "RunCostTracker record run={} provider={} model={} in={} out={} "
              + "cacheWrite={} cacheRead={} call#{} totals[in={}, out={}, ${}]",
          runId,
          provider,
          model,
          inTok,
          outTok,
          cacheWrite,
          cacheRead,
          acc.calls.get(),
          acc.inputTokens.get(),
          acc.outputTokens.get(),
          String.format("%.6f", acc.costMicros.get() / 1_000_000.0));
    }
    return new CallUsage(
        provider, model, inTok, outTok, cacheWrite, cacheRead, callCost, callIndex, reasoningTok);
  }

  /** Current live cost snapshot, or zero-init if unknown. */
  public Snapshot snapshot(String runId) {
    Accumulator acc = usageRegistry.run(runId);
    if (acc == null) return new Snapshot(0, 0, 0, 0, 0.0, 0);
    return acc.toSnapshot();
  }

  /**
   * Returns one coherent snapshot only while this JVM owns the accumulator. Unlike a separate
   * presence check plus {@link #snapshot}, this cannot observe removal between those two reads.
   */
  public java.util.Optional<Snapshot> liveSnapshot(String runId) {
    Accumulator acc = runId == null ? null : usageRegistry.run(runId);
    return acc == null ? java.util.Optional.empty() : java.util.Optional.of(acc.toSnapshot());
  }

  /** Per-task snapshot, or zero-init if the tracker never saw task-scoped calls. */
  public Snapshot snapshotTask(String runId, String taskId) {
    if (runId == null || taskId == null) return new Snapshot(0, 0, 0, 0, 0.0, 0);
    Accumulator acc = usageRegistry.task(runId, taskId);
    return acc == null ? new Snapshot(0, 0, 0, 0, 0.0, 0) : acc.toSnapshot();
  }

  /**
   * Terminal snapshot; retain the same accumulator for bounded late work and repeated finalization.
   */
  public Snapshot finalizeRun(String runId) {
    Accumulator acc = usageRegistry.retire(runId);
    return acc == null ? new Snapshot(0, 0, 0, 0, 0.0, 0) : acc.toSnapshot();
  }

  /**
   * Rough pre-run estimate from a list of complexity strings (one per planned task). Used by
   * RunOrchestrator to populate {@code cost_estimate_low / high}, {@code credits_charged}, and
   * {@code hard_cap_usd} before execution.
   *
   * <p>Does not attempt to match V1's {@code CostEstimator} precisely — V2 has a simpler pipeline
   * (no compiler agent, deterministic reviewer passes) and a flat per-task token model is enough
   * for UI display. Actual cost comes from the real token tracker at terminal state.
   */
  public Estimate estimateRun(
      String provider, String model, java.util.List<String> taskComplexities) {
    Optional<ModelPricing> found =
        pricingRepo.findByIdProviderAndIdModel(providerKey(provider), model);
    double inRate = found.map(ModelPricing::getInputCostPer1m).orElse(0.0);
    double outRate = found.map(ModelPricing::getOutputCostPer1m).orElse(0.0);

    int totalIn = OVERHEAD_INPUT_TOKENS;
    int totalOut = OVERHEAD_OUTPUT_TOKENS;
    int tasks = 0;
    if (taskComplexities != null) {
      tasks = taskComplexities.size();
      for (String c : taskComplexities) {
        int[] band = bandFor(c);
        totalIn += band[0];
        totalOut += band[1];
      }
    }

    double low =
        Math.max(
            MIN_ESTIMATE_LOW_USD,
            (totalIn / 1_000_000.0) * inRate + (totalOut / 1_000_000.0) * outRate);
    double high = low * HIGH_MULTIPLIER;
    double buffered = (low + high) / 2.0 * 1.10; // +10% estimation buffer
    int credits = Math.max(1, (int) Math.ceil(buffered / USD_PER_CREDIT));
    double hardCap = credits * USD_PER_CREDIT;
    return new Estimate(low, high, credits, hardCap, tasks);
  }

  /**
   * Total complexity weight of a plan — LOW=1, MEDIUM=2, HIGH=3 per task. This is the single
   * plan-mass signal that scales the reviewer evidence bands and the tail multiplier, so two
   * different plans on the same route always price differently while the same plan reproduces the
   * same estimate.
   */
  private static int complexityWeight(java.util.List<String> taskComplexities) {
    if (taskComplexities == null) return 0;
    int weight = 0;
    for (String c : taskComplexities) {
      weight +=
          switch (c == null ? "MEDIUM" : c.toUpperCase()) {
            case "LOW" -> 1;
            case "HIGH" -> 3;
            default -> 2;
          };
    }
    return weight;
  }

  /**
   * Plan-scaled high-band multiplier, capped at {@link #HIGH_MULTIPLIER}. Small standalone plans
   * have a bounded downside (the worker caps are small and the reviewer reads little), so their
   * tail factor stays near {@link #TAIL_MULTIPLIER_BASE}; multi-repo project plans carry the
   * reviewer/codemap escalation tails the 2026-05-13 audit measured and grow toward the 3.0 cap.
   */
  private static double tailMultiplier(int complexityWeight, int repoCount, boolean projectScoped) {
    double multiplier =
        TAIL_MULTIPLIER_BASE
            + 0.15 * complexityWeight
            + (projectScoped ? 0.4 : 0.0)
            + 0.2 * Math.max(0, repoCount - 1);
    return Math.min(HIGH_MULTIPLIER, multiplier);
  }

  private static int[] bandFor(String complexity) {
    if (complexity == null) return TOKENS_MEDIUM;
    return switch (complexity.toUpperCase()) {
      case "LOW" -> TOKENS_LOW;
      case "HIGH" -> TOKENS_HIGH;
      default -> TOKENS_MEDIUM;
    };
  }

  public record Estimate(
      double lowUsd, double highUsd, int credits, double hardCapUsd, int taskCount) {}

  public record CallUsage(
      String provider,
      String model,
      long inputTokens,
      long outputTokens,
      long cacheWriteTokens,
      long cacheReadTokens,
      double costUsd,
      long callIndex,
      long reasoningTokens) {
    static CallUsage empty(String provider, String model) {
      return new CallUsage(provider, model, 0, 0, 0, 0, 0.0, 0, 0);
    }
  }

  /**
   * Tier-aware estimate: each task's cost uses the model that will actually run it (resolved via
   * {@link ModelResolver} per complexity → tier mapping). HIGH tasks price at PLANNING tier rates
   * (e.g. Sonnet / gpt-5.4); LOW and MEDIUM both price at WORKHORSE tier rates because that is the
   * executor's default worker route (RR-066 — LOW no longer estimates at LIGHTWEIGHT). Reflects the
   * real dispatch done by {@code SequentialExecutor}.
   *
   * <p>v2.6.2 slice 5 — convenience overload that defaults to a null strategy (legacy single-phase
   * planner shape). New callers should pass an explicit {@link
   * com.navneet.executespec.agent.PlanStrategy} so the estimate accounts for hierarchical-pipeline
   * phase costs.
   */
  public Estimate estimateRunTierAware(String provider, java.util.List<String> taskComplexities) {
    return estimateRunTierAware(provider, taskComplexities, null);
  }

  /**
   * 2026-05-13 audit overload — includes {@code repoCount} (number of linked repos in the
   * workspace) and {@code isProjectScoped} (drives codemap cost). Callers that have these signals
   * should prefer this variant; the no-arg + 3-arg variants stay for back-compat and use defaults
   * (repoCount=1, isProjectScoped=false) which historically under-estimate multi-repo project runs.
   *
   * <p>Closes audit run 6024f510 RC-1 / RC-2 / RC-3 (cost-estimation accuracy) — the old estimator
   * missed reviewer cost entirely, missed accuracy assessment, missed per-repo codemap, and missed
   * Anthropic cache-write overhead. On run 6024f510 (SINGLE_SHOT × 1 LOW task × 3-repo project ×
   * Anthropic), the old estimate was $0.05-$0.09 against an actual $1.04 (12× miss). With this
   * overload it lands at ~$0.40-$1.10 — actual sits in-band.
   */
  public Estimate estimateRunTierAware(
      String provider,
      java.util.List<String> taskComplexities,
      com.navneet.executespec.agent.PlanStrategy strategy,
      int repoCount,
      boolean isProjectScoped) {
    return estimateRunTierAware(
        provider, taskComplexities, strategy, repoCount, isProjectScoped, null);
  }

  /**
   * Model-aware estimate. When {@code modelOverride} is a non-blank model id, every tier is priced
   * against that exact model — mirroring a per-run/org model pin ({@code
   * RunModelOverrides.withRunPin} overrides all tiers), so the estimate changes when the selected
   * model changes even within one provider. When null, each tier uses its provider default (the
   * historical behaviour).
   */
  public Estimate estimateRunTierAware(
      String provider,
      java.util.List<String> taskComplexities,
      com.navneet.executespec.agent.PlanStrategy strategy,
      int repoCount,
      boolean isProjectScoped,
      String modelOverride) {
    String matrixProvider = provider == null ? "OPENAI" : provider.toUpperCase();
    LlmProvider p;
    try {
      p = LlmProvider.valueOf(matrixProvider);
    } catch (Exception e) {
      return estimateRun(provider, null, taskComplexities);
    }

    String pinned = modelOverride == null || modelOverride.isBlank() ? null : modelOverride.trim();
    int totalTasks = taskComplexities == null ? 0 : taskComplexities.size();
    int planWeight = complexityWeight(taskComplexities);
    double workerCost = computeWorkerCost(p, taskComplexities, pinned);
    double planningPhaseCost = computePlanningPhaseCost(p, strategy, totalTasks, pinned);
    double postPlanningCost =
        computePostPlanningCost(p, repoCount, isProjectScoped, totalTasks, planWeight, pinned);
    double cacheOverhead = computeCacheWriteOverhead(p, workerCost + postPlanningCost);

    double low =
        Math.max(
            MIN_ESTIMATE_LOW_USD,
            workerCost + planningPhaseCost + postPlanningCost + cacheOverhead);
    double high = low * tailMultiplier(planWeight, repoCount, isProjectScoped);
    double buffered = (low + high) / 2.0 * BUFFERED_MULTIPLIER;
    int credits = Math.max(1, (int) Math.ceil(buffered / USD_PER_CREDIT));
    double hardCap = credits * USD_PER_CREDIT;
    return new Estimate(low, high, credits, hardCap, totalTasks);
  }

  /**
   * Canonical expected provider:model set for the plan phases represented by historical pricing.
   * Resolution intentionally occurs under the active run's exact pin/org matrix overlay. BUILD
   * post-planning work uses PLANNING and WORKHORSE. LIGHTWEIGHT is always included because every
   * successful BUILD journey invokes the title summarizer, including SINGLE_SHOT; an explicit LOW
   * LIGHTWEIGHT start uses that same tier. Returning null makes history fail closed to the formula.
   */
  public String expectedRouteFingerprint(
      String provider,
      List<String> taskComplexities,
      com.navneet.executespec.agent.PlanStrategy strategy,
      String lowComplexityWorkerStartTier) {

    LlmProvider requestedProvider;
    try {
      requestedProvider =
          LlmProvider.valueOf((provider == null ? "OPENAI" : provider).toUpperCase());
    } catch (IllegalArgumentException e) {
      return null;
    }

    EnumSet<AgentTier> costBearingTiers =
        EnumSet.of(AgentTier.PLANNING, AgentTier.WORKHORSE, AgentTier.LIGHTWEIGHT);
    if (taskComplexities != null
        && taskComplexities.stream().anyMatch(c -> "HIGH".equalsIgnoreCase(c))) {
      costBearingTiers.add(AgentTier.PLANNING);
    }
    if ("LIGHTWEIGHT".equalsIgnoreCase(lowComplexityWorkerStartTier)
        && taskComplexities != null
        && taskComplexities.stream().anyMatch(c -> "LOW".equalsIgnoreCase(c))) {
      costBearingTiers.add(AgentTier.LIGHTWEIGHT);
    }

    try {
      java.util.TreeSet<String> routes = new java.util.TreeSet<>();
      for (AgentTier tier : costBearingTiers) {
        ResolvedModel route = modelResolver.resolveConfigured(requestedProvider, tier);
        if (route == null || route.getActualProvider() == null || route.getModel() == null)
          return null;
        routes.add(
            route.getActualProvider().name()
                + ":"
                + route.getModel().trim().toLowerCase(java.util.Locale.ROOT));
      }
      return routes.isEmpty() ? null : String.join(",", routes);
    } catch (RuntimeException unresolvedRoute) {
      return null;
    }
  }

  /** Shared worker-cost computation, extracted so the new + old variants stay in sync. */
  private double computeWorkerCost(LlmProvider p, java.util.List<String> taskComplexities) {
    return computeWorkerCost(p, taskComplexities, null);
  }

  private double computeWorkerCost(
      LlmProvider p, java.util.List<String> taskComplexities, String modelOverride) {
    if (taskComplexities == null) return 0.0;
    double total = 0.0;
    for (String c : taskComplexities) {
      AgentTier tier =
          switch (c == null ? "MEDIUM" : c.toUpperCase()) {
              // RR-066 (2026-07-22) billing/cap integrity: the production executor
              // (SequentialExecutor.tierConfigFor) routes LOW workers to WORKHORSE by default — LOW
              // only drops to LIGHTWEIGHT when a run explicitly opts in via
              // execution.continuation.low-complexity-worker-start-tier=LIGHTWEIGHT. This estimator
              // must mirror the DEFAULT the executor actually uses, or LOW-run estimates, credit
              // authorization and hard caps are materially understated (premature budget stop, or
              // platform COGS beyond the authorized estimate). Estimate the conservative default
              // (WORKHORSE); an opt-in cheaper start tier only ever spends less than estimated.
            case "LOW" -> AgentTier.WORKHORSE;
            case "HIGH" -> AgentTier.PLANNING;
            default -> AgentTier.WORKHORSE;
          };
      double[] r = tierRatesWithOverride(p, tier, modelOverride);
      int[] band = bandFor(c);
      total += (band[0] / 1_000_000.0) * r[0] + (band[1] / 1_000_000.0) * r[1];
    }
    return total;
  }

  /**
   * Rate lookup that honours an explicit per-run model pin: when {@code modelOverride} is set every
   * tier is priced against that model for the estimate provider; otherwise the tier default
   * resolves as before (which itself still honours a bound {@code RunModelOverrides} overlay).
   */
  private double[] tierRatesWithOverride(LlmProvider p, AgentTier tier, String modelOverride) {
    if (modelOverride != null && !modelOverride.isBlank()) {
      PricingLookup lookup =
          lookupPricing(p.name(), modelOverride.trim())
              .orElseThrow(
                  () ->
                      new IllegalStateException(
                          "MODEL_PRICING_UNAVAILABLE: " + p.name() + "/" + modelOverride.trim()));
      return rates(lookup.pricing());
    }
    return ratesForTier(p, tier);
  }

  /**
   * Cost of every LLM phase that runs AFTER the planner+workers but is invariant of strategy:
   * reviewer (general + optionally wiring + multi-repo scaling), accuracy assessment, validation
   * report generation, per-repo codemap (project-scoped only).
   *
   * <p>2026-08-05 — the reviewer general/fix-build bands scale with the plan's complexity weight
   * instead of a fixed 40k/35k input: the reviewer reads what the workers wrote, and a one-task LOW
   * plan produces a fraction of the changed surface an eight-task HIGH plan does. Bounded by {@link
   * #REVIEWER_DYNAMIC_INPUT_CAP} so huge plans stay at the old pessimistic ceiling.
   */
  private double computePostPlanningCost(
      LlmProvider p,
      int repoCount,
      boolean isProjectScoped,
      int totalTasks,
      int planComplexityWeight,
      String modelOverride) {
    double[] planningRates = tierRatesWithOverride(p, AgentTier.PLANNING, modelOverride);
    double[] workhorseRates = tierRatesWithOverride(p, AgentTier.WORKHORSE, modelOverride);

    // Reviewer general pass — always runs on terminal-state workspaces; band scales with the
    // plan mass it will actually have to read.
    int[] reviewerBand = reviewerDynamicBand(planComplexityWeight);
    double reviewerGeneral = cost(reviewerBand, planningRates);

    // Reviewer wiring pass — skipped on single-repo × single-task (see RunOrchestrator
    // 2026-05-13 broadened gate). For estimation we ASSUME wiring runs unless the run is
    // single-repo single-task, mirroring the gate.
    boolean wiringRuns = !(repoCount <= 1 && totalTasks <= 1);
    double reviewerWiring = wiringRuns ? cost(REVIEWER_WIRING_PASS_TOKENS, planningRates) : 0.0;
    if (wiringRuns && repoCount > 1) {
      reviewerWiring += (repoCount - 1) * cost(REVIEWER_PER_EXTRA_REPO_TOKENS, planningRates);
    }

    // RL-2026-05-041 (audit #9) — reviewer fix-build THIRD pass, probabilistically (only fires when
    // the final build is red). Expected cost = probability × pass cost. Closes a phase the estimate
    // previously ignored entirely. Same plan-scaled band as the general pass: the fix-build pass
    // re-reads the same changed surface plus the build error.
    double reviewerFixBuild = FIX_BUILD_PASS_PROBABILITY * cost(reviewerBand, planningRates);

    // Accuracy assessment — runs once per terminal state on every run.
    double accuracy = cost(ACCURACY_ASSESSMENT_TOKENS, planningRates);

    // Validation report markdown narration — small WORKHORSE call.
    double validationReport = cost(VALIDATION_REPORT_TOKENS, workhorseRates);

    // Codemap — per-repo, project-scoped runs only. Cached after first generation, but we
    // assume cold-cache on estimate for safety.
    double codemap =
        isProjectScoped
            ? Math.max(1, repoCount) * cost(CODEMAP_PER_REPO_TOKENS, planningRates)
            : 0.0;

    return reviewerGeneral
        + reviewerWiring
        + reviewerFixBuild
        + accuracy
        + validationReport
        + codemap;
  }

  /**
   * Anthropic 5-min cache write costs 125% of the input rate per tokens written. ~30% of total
   * input is typically written on the first run. No-op for OpenAI / Gemini.
   */
  private double computeCacheWriteOverhead(LlmProvider p, double inputDrivenCostUsd) {
    if (p != LlmProvider.ANTHROPIC) return 0.0;
    // The 25% premium applies to the WRITE-fraction of input; total cost is input-driven by the
    // factor (input_rate × tokens_in), so a back-of-the-envelope is: 0.30 × 0.25 × inputDrivenCost.
    return ANTHROPIC_CACHE_WRITE_INPUT_FRACTION * 0.25 * inputDrivenCostUsd;
  }

  /**
   * v2.6.2 slice 5 — strategy-aware estimate. Adds the per-strategy hierarchical- planner phase
   * costs on top of the worker cost:
   *
   * <pre>
   *   SINGLE_SHOT — workers only (heuristic-fast-path bypasses every LLM call)
   *   SMALL       — classifier (LIGHTWEIGHT) + outline (PLANNING, FULL_PLAN) + workers
   *   MEDIUM      — classifier + outline + coherence (LIGHTWEIGHT) + workers
   *   LARGE       — classifier + outline (SKELETON) + N expansion (WORKHORSE)
   *                 + coherence + workers
   *   LEGACY      — same as LARGE plus a sub-outline + sub-expansion fan-out per
   *                 expected EPIC task (depth-2 cap, ~25% of skeletons assumed EPIC)
   * </pre>
   *
   * Per-phase token bands are coarse but match the configured agent maxTokens and what live runs
   * have actually burned. They are intentionally pessimistic on the high side so {@code
   * costEstimateHigh} doesn't undercount; the silent hard cap is computed off the buffered
   * midpoint.
   */
  public Estimate estimateRunTierAware(
      String provider,
      java.util.List<String> taskComplexities,
      com.navneet.executespec.agent.PlanStrategy strategy) {
    // 2026-05-13 audit Stage 1: route through the 5-arg variant with defaults that match
    // pre-audit behaviour (1 repo, NOT project-scoped → no codemap cost). New callers should
    // pass explicit repoCount + isProjectScoped instead of using this back-compat path.
    return estimateRunTierAware(provider, taskComplexities, strategy, 1, false);
  }

  // Token bands per agent (input / output) — pessimistic on the high side.

  /**
   * SmartClassifierAgent: LIGHTWEIGHT, ~prompt + spec + repo context. Skip when heuristic fast path
   * catches the spec (estimated ~30% of SMALL traffic).
   */
  private static final int[] CLASSIFIER_TOKENS = {1_500, 200};

  /** OutlinePlannerAgent FULL_PLAN: PLANNING, full plan in one call. */
  private static final int[] OUTLINE_FULL_TOKENS = {8_000, 6_000};

  /** OutlinePlannerAgent SKELETON_ONLY: PLANNING, skeleton-only, smaller output. */
  private static final int[] OUTLINE_SKELETON_TOKENS = {8_000, 2_500};

  /** TaskExpanderAgent (per task): WORKHORSE, ~plan context + skeleton + body. */
  private static final int[] EXPANDER_PER_TASK_TOKENS = {3_500, 1_500};

  /** CoherencePlannerAgent: LIGHTWEIGHT, ~assembled plan + small patch list. */
  private static final int[] COHERENCE_TOKENS = {5_000, 800};

  /** Per-EPIC sub-outline cost (LEGACY only) — same shape as a SKELETON outline. */
  private static final int[] SUB_OUTLINE_TOKENS = {4_000, 1_500};

  /** Fraction of LEGACY skeletons we assume will be EPIC (drives sub-outline + sub-expand cost). */
  private static final double LEGACY_EPIC_RATIO = 0.25;

  /** Children-per-EPIC assumption (Classification.MEDIUM caps at 4). */
  private static final int LEGACY_CHILDREN_PER_EPIC = 3;

  // Post-planning agents the estimator USED to ignore (Stage 1, audit 2026-05-13)

  /**
   * ReviewerAgent general pass: PLANNING tier, reads many files + emits structured patches.
   * Calibrated against run 6024f510 (51,780 in / 4,750 out — that was BOTH general + wiring on a
   * 3-repo project; single-pass alone is ~half that). Per-repo multiplier handles multi-repo
   * project workspaces where wiring scans across multiple repos.
   */
  // RL-2026-05-041 (audit #9): bumped 18k→40k input. The general pass reads the terminal workspace
  // AND runs PostEditFormatter over the changed files; 18k under-modeled real multi-file reviews.
  // 2026-08-05 (P2 route-templated-estimate fix): replaced the fixed 40k/3k band with a
  // plan-scaled band — base + per-complexity-weight growth, capped at the old pessimistic
  // ceiling — so a one-task LOW plan is not billed the review cost of a large multi-task plan.
  private static final int REVIEWER_DYNAMIC_INPUT_BASE = 6_000;

  private static final int REVIEWER_DYNAMIC_INPUT_PER_WEIGHT = 4_000;
  private static final int REVIEWER_DYNAMIC_INPUT_CAP = 60_000;
  private static final int REVIEWER_DYNAMIC_OUTPUT_BASE = 1_200;
  private static final int REVIEWER_DYNAMIC_OUTPUT_PER_WEIGHT = 400;
  private static final int REVIEWER_DYNAMIC_OUTPUT_CAP = 4_000;

  /**
   * Reviewer general/fix-build band scaled by the plan's complexity weight (LOW=1/MED=2/HIGH=3).
   */
  private static int[] reviewerDynamicBand(int planComplexityWeight) {
    int weight = Math.max(1, planComplexityWeight);
    return new int[] {
      Math.min(
          REVIEWER_DYNAMIC_INPUT_CAP,
          REVIEWER_DYNAMIC_INPUT_BASE + REVIEWER_DYNAMIC_INPUT_PER_WEIGHT * weight),
      Math.min(
          REVIEWER_DYNAMIC_OUTPUT_CAP,
          REVIEWER_DYNAMIC_OUTPUT_BASE + REVIEWER_DYNAMIC_OUTPUT_PER_WEIGHT * weight)
    };
  }

  /**
   * ReviewerAgent wiring pass: same tier, narrower scope but reads ALL routers / barrels / import
   * graphs. Skipped when {@code skipWiringPass=true} (single-repo × single-task runs).
   * RL-2026-05-041 (audit #9): bumped 15k→30k input — the wiring pass reads the full import/router
   * graph.
   */
  private static final int[] REVIEWER_WIRING_PASS_TOKENS = {30_000, 2_500};

  // RL-2026-05-041 (audit #9) — reviewer fix-build THIRD pass (RL-2026-05-019, flag
  // reviewer.third-pass.enabled default ON): when the final build is still red after the earlier
  // passes, ONE more targeted pass runs (up to 25 iters / 360s) with the verbatim build error.
  // 2026-08-05: priced with the same plan-scaled reviewerDynamicBand as the general pass (it
  // re-reads the same changed surface), still weighted by FIX_BUILD_PASS_PROBABILITY.

  /** Fraction of runs whose final build is red and trigger the reviewer fix-build third pass. */
  private static final double FIX_BUILD_PASS_PROBABILITY = 0.35;

  /**
   * Extra reviewer cost PER additional linked repo beyond the first. Captures multi-repo wiring
   * scans + cross-repo invariant checks. Applied to the wiring-pass band.
   */
  private static final int[] REVIEWER_PER_EXTRA_REPO_TOKENS = {8_000, 1_000};

  /**
   * AccuracyAssessmentService: PLANNING tier, scores spec adherence. Calibrated to ~6k in / 1k out
   * per run on the kind of file tree + key-files sample size we feed it.
   */
  private static final int[] ACCURACY_ASSESSMENT_TOKENS = {6_000, 1_000};

  /**
   * ValidationReportGenerator (WORKHORSE) — produces the markdown report at run end. Small; mostly
   * summary tokens.
   */
  private static final int[] VALIDATION_REPORT_TOKENS = {4_000, 1_500};

  /**
   * Codemap generation per repo (project-scoped runs only). Project-level runs invoke {@code
   * CodeMapGenerator} per linked repo at plan-time when the codemap is stale or missing. Calibrated
   * to ~3k in / 1.5k out per repo. PLANNING tier in practice.
   */
  private static final int[] CODEMAP_PER_REPO_TOKENS = {3_000, 1_500};

  /**
   * Anthropic cache-write overhead. The 5-minute cache write costs 125% of the input rate per
   * tokens written. For a typical run the cache write is ~30% of total input. Apply only to
   * Anthropic runs.
   */
  private static final double ANTHROPIC_CACHE_WRITE_INPUT_FRACTION = 0.30;

  private double computePlanningPhaseCost(
      LlmProvider p, com.navneet.executespec.agent.PlanStrategy strategy, int totalTasks) {
    return computePlanningPhaseCost(p, strategy, totalTasks, null);
  }

  private double computePlanningPhaseCost(
      LlmProvider p,
      com.navneet.executespec.agent.PlanStrategy strategy,
      int totalTasks,
      String modelOverride) {
    // Pre-resolved per-tier rates for this provider (model pin priced across every tier).
    double[] lightweightRates = tierRatesWithOverride(p, AgentTier.LIGHTWEIGHT, modelOverride);
    double[] workhorseRates = tierRatesWithOverride(p, AgentTier.WORKHORSE, modelOverride);
    double[] planningRates = tierRatesWithOverride(p, AgentTier.PLANNING, modelOverride);

    if (strategy == null) {
      // Legacy single-phase planner shape — preserves slice-1-and-earlier
      // estimates for SINGLE_SHOT/legacy fallbacks.
      return cost(OVERHEAD_INPUT_TOKENS, OVERHEAD_OUTPUT_TOKENS, planningRates);
    }
    return switch (strategy) {
        // SINGLE_SHOT bypasses the LLM entirely (heuristic fast path) — no
        // phase overhead beyond the synthesised plan + workers.
      case SINGLE_SHOT -> 0.0;
        // SMALL: classifier (LIGHTWEIGHT) + outline FULL_PLAN (PLANNING). No coherence.
      case SMALL ->
          cost(CLASSIFIER_TOKENS, lightweightRates) + cost(OUTLINE_FULL_TOKENS, planningRates);
        // MEDIUM: classifier + outline FULL_PLAN + coherence.
      case MEDIUM ->
          cost(CLASSIFIER_TOKENS, lightweightRates)
              + cost(OUTLINE_FULL_TOKENS, planningRates)
              + cost(COHERENCE_TOKENS, lightweightRates);
        // LARGE: classifier + outline SKELETON + N parallel expanders + coherence.
      case LARGE ->
          cost(CLASSIFIER_TOKENS, lightweightRates)
              + cost(OUTLINE_SKELETON_TOKENS, planningRates)
              + totalTasks * cost(EXPANDER_PER_TASK_TOKENS, workhorseRates)
              + cost(COHERENCE_TOKENS, lightweightRates);
        // LEGACY: LARGE shape + per-EPIC sub-outline + sub-expansion fan-out.
        // Assume LEGACY_EPIC_RATIO of skeletons are EPIC, each spawning
        // LEGACY_CHILDREN_PER_EPIC sub-LEAFs.
      case LEGACY -> {
        double base =
            cost(CLASSIFIER_TOKENS, lightweightRates)
                + cost(OUTLINE_SKELETON_TOKENS, planningRates)
                + totalTasks * cost(EXPANDER_PER_TASK_TOKENS, workhorseRates)
                + cost(COHERENCE_TOKENS, lightweightRates);
        int epicCount = (int) Math.ceil(totalTasks * LEGACY_EPIC_RATIO);
        int extraChildren = epicCount * LEGACY_CHILDREN_PER_EPIC;
        yield base
            + epicCount * cost(SUB_OUTLINE_TOKENS, planningRates)
            + extraChildren * cost(EXPANDER_PER_TASK_TOKENS, workhorseRates);
      }
    };
  }

  private double[] ratesForTier(LlmProvider p, AgentTier tier) {
    try {
      ResolvedModel rm = modelResolver.resolve("WorkerAgent", p, tier);
      return rates(rm.getActualProvider().name().toLowerCase(), rm.getModel());
    } catch (Exception e) {
      return new double[] {0.0, 0.0};
    }
  }

  private static double cost(int[] band, double[] rates) {
    return (band[0] / 1_000_000.0) * rates[0] + (band[1] / 1_000_000.0) * rates[1];
  }

  private static double cost(int inputTokens, int outputTokens, double[] rates) {
    return (inputTokens / 1_000_000.0) * rates[0] + (outputTokens / 1_000_000.0) * rates[1];
  }

  private double[] rates(String providerLower, String model) {
    return pricingRepo
        .findByIdProviderAndIdModel(providerKey(providerLower), model)
        .map(
            mp ->
                new double[] {
                  mp.getInputCostPer1m() != null ? mp.getInputCostPer1m() : 0.0,
                  mp.getOutputCostPer1m() != null ? mp.getOutputCostPer1m() : 0.0
                })
        .orElse(new double[] {0.0, 0.0});
  }

  /**
   * Price a token volume against a specific (provider, model) for the pre-submit Launch estimate.
   * When {@code model} is blank or unpriced, falls back to the provider's WORKHORSE-tier default
   * model rate rather than the silent {@code {0,0}} that {@link #rates} returns — so a selected
   * model that isn't in the pricing matrix still produces a non-zero, provider-appropriate figure.
   * Returns 0 only when the provider itself cannot be resolved to any rate.
   */
  public double estimateTokenCostUsd(
      String provider, String model, long inputTokens, long outputTokens) {
    double[] r = ratesForModelOrProviderDefault(provider, model);
    return (inputTokens / 1_000_000.0) * r[0] + (outputTokens / 1_000_000.0) * r[1];
  }

  /**
   * Conservative pre-dispatch price projection for one provider call.
   *
   * <p>This is an estimate, not provider billing certainty: tokenization and cache fate are only
   * authoritative after the response. The caller supplies a deterministic input-token estimate;
   * this method adds 25% input headroom, prices every input token at the uncached rate (at the
   * 1.25x cache-write rate for Anthropic), and reserves the full requested output ceiling. Missing
   * route pricing returns {@link OptionalDouble#empty()} and must never be interpreted as zero.
   */
  public OptionalDouble estimateConservativeCallCostUsd(
      String provider, String model, long estimatedInputTokens, long maxOutputTokens) {
    PricingLookup lookup = lookupPricing(provider, model).orElse(null);
    if (lookup == null) return OptionalDouble.empty();
    ModelPricing pricing = lookup.pricing();
    double inputRate = pricing.getInputCostPer1m() == null ? 0.0 : pricing.getInputCostPer1m();
    double outputRate = pricing.getOutputCostPer1m() == null ? 0.0 : pricing.getOutputCostPer1m();
    if (inputRate <= 0.0 && outputRate <= 0.0) return OptionalDouble.empty();
    long inputWithHeadroom = saturatingScale(Math.max(0L, estimatedInputTokens), 1.25);
    double effectiveInputRate =
        "anthropic".equalsIgnoreCase(lookup.pricingProvider())
            ? inputRate * CACHE_WRITE_MULTIPLIER
            : inputRate;
    double estimate =
        (inputWithHeadroom / 1_000_000.0) * effectiveInputRate
            + (Math.max(0L, maxOutputTokens) / 1_000_000.0) * outputRate;
    return Double.isFinite(estimate) && estimate > 0.0
        ? OptionalDouble.of(estimate)
        : OptionalDouble.empty();
  }

  /**
   * Resolve per-1M input/output rates for the selected model, falling back to the provider's
   * WORKHORSE-tier default when the model is blank/unpriced. Exposed for the Launch estimate so it
   * can price historical token volume against whichever model the user is about to select.
   */
  public double[] ratesForModelOrProviderDefault(String provider, String model) {
    if (provider == null || provider.isBlank()) return new double[] {0.0, 0.0};
    if (model != null && !model.isBlank()) {
      Optional<PricingLookup> lookup = lookupPricing(provider, model.trim());
      if (lookup.isPresent()) return rates(lookup.orElseThrow().pricing());
    }
    try {
      LlmProvider p = LlmProvider.valueOf(provider.toUpperCase());
      return ratesForTier(p, AgentTier.WORKHORSE);
    } catch (Exception e) {
      return new double[] {0.0, 0.0};
    }
  }

  /**
   * Provider-aware pricing. The "normal input" calculation differs by provider because each API
   * reports {@code input_tokens} / {@code prompt_tokens} differently relative to the cache fields:
   *
   * <ul>
   *   <li><b>Anthropic</b> — {@code input_tokens} EXCLUDES cache (verified via Spring AI 1.1.4's
   *       {@code AnthropicChatModel.getDefaultUsage} decompilation 2026-05-04: only {@code
   *       inputTokens()} flows into Spring AI's promptTokens). Cache fields are independent. So
   *       {@code normalIn = inTok} — no subtraction.
   *   <li><b>OpenAI</b> — {@code prompt_tokens} INCLUDES cached_tokens. The cached_tokens count is
   *       a SUBSET. So {@code normalIn = inTok - cacheRead} to extract the uncached billable
   *       portion. OpenAI has no cache_write concept (caching is automatic + free to populate).
   *   <li><b>Gemini</b> — {@code promptTokenCount} INCLUDES {@code cachedContentTokenCount}. Same
   *       shape as OpenAI: subtract. Gemini also bills thinking tokens at the OUTPUT rate; those
   *       are folded into {@code outTok} by the caller (record method) so the math here stays
   *       uniform.
   * </ul>
   *
   * <p>Cache write multiplier is Anthropic-specific (5-min ephemeral cache: 125% of base input);
   * OpenAI + Gemini have no cache write concept so callers pass {@code cacheWrite=0} for those
   * providers and the term zeroes out. Cache read multiplier (10%) is roughly accurate for
   * Anthropic (10%); OpenAI's actual cached rate is closer to 50% on most models and Gemini's is
   * 25% on context-cached content — those would need per-provider rates if this code path actually
   * fires for them, but as of 2026-05-04 OpenAI/Gemini cache reads are 0 in our flow (auto-caching
   * for OpenAI is hit-or-miss + we don't enable Gemini context caching).
   */
  /**
   * Public cost helper for callers that aren't going through the run-tracking flow (per-PR review,
   * code-review scan, architecture/doc generation). Computes USD from tokens via the same pricing
   * matrix the recording path uses; no cache_write / cache_read accounting (those callers don't
   * expose those counts), so the result is an upper-bound when cached input is involved — matches
   * what we'd record for a non-cached call. Returns 0 if pricing is missing for the provider/model
   * tuple, same as the recording path.
   */
  public double computeCost(String provider, String model, int inTok, int outTok) {
    return priceCall(provider, model, inTok, outTok, 0, 0);
  }

  /**
   * 2026-05-06 — single source of truth. Cache-read pricing is now read directly from the {@code
   * cached-input-per-1m} field on each model in the YAML matrix, NOT from a hardcoded per-provider
   * multiplier. The audit (docs/reports/model-mapping-audit-2026-05-06.md §4 #4) found the prior
   * multiplier-based code ignored YAML's cache rate for OpenAI + Gemini — YAML now reflects each
   * provider's documented rate (Anthropic 10%, OpenAI 50%, Gemini 10% of input — corrected from a
   * mistaken 25% on 2026-05-21 against ai.google.dev's 90% context-cache discount) and this method
   * does the math directly.
   *
   * <p>Token-input semantics still differ by provider:
   *
   * <ul>
   *   <li>Anthropic: {@code input_tokens} is uncached only — don't subtract {@code cacheRead}.
   *   <li>OpenAI / Gemini: {@code prompt_tokens} / {@code promptTokenCount} INCLUDES cached tokens
   *       — subtract to get uncached count.
   * </ul>
   */
  private double priceCall(
      String provider, String model, long inTok, long outTok, long cacheWrite, long cacheRead) {
    PricingLookup lookup = lookupPricing(provider, model).orElse(null);
    if (lookup == null) {
      log.debug(
          "RunCostTracker: no pricing for {}/{} — recording tokens without cost", provider, model);
      return 0.0;
    }
    ModelPricing p = lookup.pricing();
    double inRate = p.getInputCostPer1m() != null ? p.getInputCostPer1m() : 0;
    double outRate = p.getOutputCostPer1m() != null ? p.getOutputCostPer1m() : 0;
    // Cache-read rate from YAML; falls back to inRate * 0.10 (Anthropic-shape default) when the
    // YAML row predates the 2026-05-06 cache-rate seeding. Defensive — every shipping model
    // SHOULD have cached_input_cost_per_1m populated by ModelPricingInitializer.
    double cacheRate =
        p.getCachedInputCostPer1m() != null ? p.getCachedInputCostPer1m() : inRate * 0.10;

    // Anthropic returns uncached input tokens directly; OpenAI + Gemini bundle cached + uncached
    // into a single count and require subtraction. This is a wire-level distinction, not a
    // pricing one — the rates above already capture the discount.
    final long normalIn =
        "anthropic".equalsIgnoreCase(provider) ? inTok : Math.max(0, inTok - cacheRead);

    double cost = 0.0;
    cost += (normalIn / 1_000_000.0) * inRate;
    cost += (cacheWrite / 1_000_000.0) * inRate * CACHE_WRITE_MULTIPLIER; // Anthropic-only
    cost += (cacheRead / 1_000_000.0) * cacheRate;
    cost += (outTok / 1_000_000.0) * outRate;
    return cost;
  }

  private Optional<PricingLookup> lookupPricing(String provider, String model) {
    String pricingProvider = provider;
    Optional<ModelPricing> found =
        pricingRepo.findByIdProviderAndIdModel(providerKey(pricingProvider), model);
    if (found.isEmpty() && "openrouter".equalsIgnoreCase(provider)) {
      pricingProvider = ownerProviderFor(model);
      found = pricingRepo.findByIdProviderAndIdModel(providerKey(pricingProvider), model);
    }
    if (found.isEmpty() && "deepseek".equalsIgnoreCase(provider) && model != null) {
      String nativeModel = model.endsWith("-native") ? model : model + "-native";
      found = pricingRepo.findByIdProviderAndIdModel(providerKey(provider), nativeModel);
    }
    String resolvedProvider = pricingProvider;
    return found.map(pricing -> new PricingLookup(resolvedProvider, pricing));
  }

  private static long saturatingScale(long value, double multiplier) {
    if (value <= 0) return 0L;
    double scaled = Math.ceil(value * multiplier);
    return !Double.isFinite(scaled) || scaled >= Long.MAX_VALUE ? Long.MAX_VALUE : (long) scaled;
  }

  private record PricingLookup(String pricingProvider, ModelPricing pricing) {}

  private static double[] rates(ModelPricing pricing) {
    return new double[] {
      pricing.getInputCostPer1m() != null ? pricing.getInputCostPer1m() : 0.0,
      pricing.getOutputCostPer1m() != null ? pricing.getOutputCostPer1m() : 0.0
    };
  }

  /**
   * V2-canonical provider key for pricing-table lookup. v2.5.13 renamed enum GOOGLE → GEMINI + YAML
   * provider rows (application.yml `provider: gemini`) so V2 and pricing table now agree on the
   * string "gemini". Legacy DB rows with provider="google" fall back through this helper via the
   * equalsIgnoreCase branch.
   */
  private static String providerKey(String provider) {
    if (provider == null) return "";
    String v = provider.toLowerCase();
    // Legacy compat — any remaining DB rows still seeded as "google"
    // before v2.5.13 will still be found when the caller passes "gemini".
    return v;
  }

  /**
   * Maps a matrix model id to its owning vendor for legacy OpenRouter cost fallback. OpenRouter
   * models with explicit matrix rows are priced by their literal {@code openrouter/model} row
   * first; older OpenRouter-routed direct-provider models fall back through this owner mapping.
   */
  private static String ownerProviderFor(String model) {
    if (model == null) return "openai";
    String m = model.toLowerCase();
    if (m.startsWith("claude")) return "anthropic";
    if (m.startsWith("gpt")) return "openai";
    if (m.startsWith("gemini")) return "gemini";
    return "openai";
  }

  /**
   * Reflectively invokes a no-arg accessor on whatever object is passed and returns the result as a
   * long. Used by the cache-token extraction path: Spring AI 1.1.4's generic {@link Usage} doesn't
   * expose Anthropic's cache fields, but the underlying {@code AnthropicApi.Usage} record does via
   * {@code cacheCreationInputTokens()} / {@code cacheReadInputTokens()}. Returns 0 on any
   * reflection failure or non-numeric result — silent fallback rather than throwing.
   */
  private static long callUsageMethodLong(Object target, String methodName) {
    if (target == null) return 0;
    try {
      var m = target.getClass().getMethod(methodName);
      Object v = m.invoke(target);
      if (v instanceof Number n) return n.longValue();
    } catch (Exception ignored) {
    }
    return 0;
  }

  /**
   * Reflectively invokes a no-arg accessor and returns the raw Object — used to walk one
   * indirection (e.g. {@code DefaultUsage.getNativeUsage()} returns the original Anthropic Usage
   * record, on which we then call {@link #callUsageMethodLong} to read the cache fields).
   */
  private static Object callUsageMethod0(Object target, String methodName) {
    if (target == null) return null;
    try {
      var m = target.getClass().getMethod(methodName);
      return m.invoke(target);
    } catch (Exception ignored) {
      return null;
    }
  }

  private static long readMetaLong(ChatResponse response, String key) {
    try {
      Object v = response.getMetadata() == null ? null : response.getMetadata().get(key);
      if (v instanceof Number n) return n.longValue();
    } catch (Exception ignored) {
    }
    return 0;
  }

  private static Double readMetaDouble(ChatResponse response, String key) {
    try {
      Object v = response.getMetadata() == null ? null : response.getMetadata().get(key);
      if (v instanceof Number n) return n.doubleValue();
      if (v instanceof String s && !s.isBlank()) return Double.parseDouble(s);
    } catch (Exception ignored) {
    }
    return null;
  }

  private static boolean shouldUseProviderReportedCost(String provider, Double cost) {
    return "openrouter".equalsIgnoreCase(provider)
        && cost != null
        && Double.isFinite(cost)
        && cost >= 0.0;
  }

  private static long safeLong(Number value) {
    return value == null ? 0 : Math.max(0L, value.longValue());
  }

  /** Explicit compatibility boundary for legacy INTEGER token columns and DTOs. */
  public static int saturatedInt(long value) {
    if (value <= 0) return 0;
    return value >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) value;
  }

  private static final class Accumulator {
    final AtomicLong inputTokens = new AtomicLong();
    final AtomicLong outputTokens = new AtomicLong();
    final AtomicLong cacheWriteTokens = new AtomicLong();
    final AtomicLong cacheReadTokens = new AtomicLong();
    final AtomicLong costMicros = new AtomicLong();
    final AtomicLong calls = new AtomicLong();
    final AtomicLong reasoningTokens = new AtomicLong(); // W0 — reasoning/thinking tokens

    Snapshot toSnapshot() {
      return new Snapshot(
          inputTokens.get(),
          outputTokens.get(),
          cacheWriteTokens.get(),
          cacheReadTokens.get(),
          costMicros.get() / 1_000_000.0,
          calls.get(),
          reasoningTokens.get());
    }
  }

  public record Snapshot(
      long inputTokens,
      long outputTokens,
      long cacheWriteTokens,
      long cacheReadTokens,
      double costUsd,
      long calls,
      long reasoningTokens) {
    /**
     * W0 (vix-leverage telemetry) — backward-compatible 6-arg constructor (reasoningTokens=0) so
     * the many existing call sites that predate the reasoning-token field keep compiling unchanged.
     * Only {@link Accumulator#toSnapshot()} populates the reasoning field.
     */
    public Snapshot(
        long inputTokens,
        long outputTokens,
        long cacheWriteTokens,
        long cacheReadTokens,
        double costUsd,
        long calls) {
      this(inputTokens, outputTokens, cacheWriteTokens, cacheReadTokens, costUsd, calls, 0);
    }
  }
}
