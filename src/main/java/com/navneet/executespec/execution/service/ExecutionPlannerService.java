package com.navneet.executespec.execution.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.navneet.executespec.agent.LlmRouter;
import com.navneet.executespec.codeintel.repository.ProjectCodeMapRepository;
import com.navneet.executespec.execution.entity.ExecutionRun;
import com.navneet.executespec.execution.entity.ExecutionSolution;
import com.navneet.executespec.execution.event.ExecutionEventTypes;
import com.navneet.executespec.execution.model.DependencyEdge;
import com.navneet.executespec.execution.model.ExecutionPlan;
import com.navneet.executespec.execution.model.FileConflict;
import com.navneet.executespec.execution.model.SolutionSpec;
import com.navneet.executespec.memory.ProjectMemoryProvider;
import com.navneet.executespec.project.entity.ProjectRepo;
import com.navneet.executespec.project.repository.ProjectRepoRepository;
import com.navneet.executespec.router.LlmProvider;
import com.navneet.executespec.router.ModelResolver;
import com.navneet.executespec.router.ResolvedModel;
import com.navneet.executespec.sse.SseBroadcaster;

import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Decomposes an approved requirement + unified architecture doc into a sequence of {@link
 * SolutionSpec}s (one per repo). Persists the decomposition as {@link ExecutionSolution} rows, plus
 * the overall JSON plan onto {@link ExecutionRun#setExecutionPlan(String)}.
 *
 * <p>Uses a single PLANNING-tier LLM call with a JSON-in-text output contract (not a tool call).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ExecutionPlannerService {

  private final LlmRouter llmRouter;
  private final ModelResolver modelResolver;
  private final ObjectMapper objectMapper;
  private final ProjectCodeMapRepository codeMapRepo;
  private final ProjectRepoRepository projectRepoRepo;
  private final ProjectMemoryProvider memoryProvider;
  private final FileConflictDetector conflictDetector;
  private final SseBroadcaster broadcaster;
  private final ExecutionLaunchPhaseStore phases;
  private final ExecutionPlanPublisher publisher;
  private final com.navneet.executespec.agent.PromptAssembler prompts;

  @Async
  @org.springframework.transaction.annotation.Transactional(
      propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
  public void generatePlan(String executionRunId) {
    var admitted = phases.begin(executionRunId, ExecutionLaunchPhaseStore.Phase.PLANNING);
    if (admitted.isEmpty()) return;
    var claim = admitted.get();
    ExecutionRun run = claim.snapshot();
    try {
      emit(run.getId(), ExecutionEventTypes.EXEC_PLANNING_STARTED, null);
      // R-324 — scope the planner's codemap view to the user's
      // launch-time repo selection when one was made. NULL/empty
      // means "every linked project repo is in scope" (today's
      // pre-R-324 default), so this is a no-op for legacy runs.
      java.util.Set<UUID> scopedRepoIds = parseSelectedRepoIds(run.getSelectedRepoIds());
      String codemapsText = buildCodemapsText(run.getProjectId(), scopedRepoIds);
      String filled =
          prompts.assemble(
              "execution_planner.txt",
              Map.of(
                  "REQUIREMENT",
                  run.getRequirement() == null ? "" : run.getRequirement(),
                  "UNIFIED_ARCH_DOC",
                  run.getUnifiedArchDoc() == null ? "(no arch doc)" : run.getUnifiedArchDoc(),
                  "CODEMAPS",
                  codemapsText,
                  "PROJECT_MEMORY",
                  memoryProvider.buildPlannerContext(run.getProjectId())));

      // v2.5.9 Bug #1a fix — honour the user's selected provider instead of
      // hardcoding OPENAI. Falls back to ANTHROPIC only when the run has no
      // provider set (shouldn't happen after v2.5.1 backfill but kept as a
      // belt-and-suspenders default).
      LlmProvider requested;
      try {
        requested =
            run.getAiProvider() != null
                ? LlmProvider.valueOf(run.getAiProvider().toUpperCase())
                : LlmProvider.ANTHROPIC;
      } catch (IllegalArgumentException ex) {
        log.warn(
            "ExecutionPlannerService run={} has invalid aiProvider='{}' — defaulting to ANTHROPIC",
            executionRunId,
            run.getAiProvider());
        requested = LlmProvider.ANTHROPIC;
      }
      ResolvedModel resolved = modelResolver.resolve("PlannerAgent", requested);
      log.info(
          "ExecutionPlannerService run={} provider={} model={}",
          executionRunId,
          resolved.providerName(),
          resolved.getModel());
      Prompt prompt =
          new Prompt(List.of(new SystemMessage(filled), new UserMessage("Emit the plan now.")));
      // v2.5.9 Bug #1b fix — NO_FALLBACK so a provider failure surfaces to the
      // user instead of silently switching providers. Users must retry with a
      // different provider explicitly.
      ChatResponse resp =
          llmRouter.callTextStrict(
              resolved.providerName(),
              resolved.getModel(),
              prompt.getInstructions(),
              "exec-plan-" + executionRunId,
              "ExecutionPlannerService",
              "execution-plan");
      String body = resp.getResult().getOutput().getText();
      ExecutionPlan plan = parsePlan(body);
      if (phases.complete(claim, current -> publisher.publish(current, plan)))
        emit(run.getId(), ExecutionEventTypes.EXEC_PLAN_READY, null);
    } catch (Exception e) {
      log.error("ExecutionPlannerService run={} failed: {}", executionRunId, e.getMessage(), e);
      // 2026-04-26 hotfix — covered by ExecutionRunCasUpdater. We're in
      // the catch after a long LLM call; the in-memory `run` reference
      // is definitely stale.
      if (phases.complete(claim, current -> current.setStatus("ABORTED")))
        emit(run.getId(), ExecutionEventTypes.EXEC_ABORTED, e.getMessage());
    }
  }

  /**
   * Package-private for unit-test access — see {@link
   * com.navneet.executespec.execution.service.ExecutionPlannerCodemapFilterTest}.
   */
  String buildCodemapsText(String projectId, java.util.Set<UUID> scopedRepoIds) {
    var maps = codeMapRepo.findByProjectId(projectId);
    if (maps.isEmpty()) return "(no codemaps)";
    // R-324 — when the user picked a subset of project repos at Launch
    // time, restrict the planner's view to those repos. Empty / null
    // scope means "no filter" (every linked repo is in scope).
    boolean filtered = scopedRepoIds != null && !scopedRepoIds.isEmpty();
    StringBuilder sb = new StringBuilder();
    int included = 0;
    for (var cm : maps) {
      if (filtered && !scopedRepoIds.contains(cm.getRepoId())) continue;
      String repoName =
          projectRepoRepo
              .findById(cm.getRepoId())
              .map(ProjectRepo::getGithubRepoFullName)
              .orElse(cm.getRepoId().toString());
      sb.append("### ")
          .append(repoName)
          .append(" (id=")
          .append(cm.getRepoId())
          .append(")\n")
          .append(truncate(cm.getContent(), 3000))
          .append("\n\n");
      included++;
    }
    if (included == 0) {
      // The user selected repos that have no codemaps yet. Surface
      // that explicitly so the planner doesn't silently fall back
      // to a "(no codemaps)" empty state, which masks the cause.
      return filtered
          ? "(no codemaps for the selected repos — analyse the project to generate them)"
          : "(no codemaps)";
    }
    return sb.toString();
  }

  /**
   * R-324 — parse the {@code execution_run.selected_repo_ids} JSONB column (stored as a JSON string
   * of UUID strings) into a Set for filtering. Tolerant of malformed values: returns an empty set
   * which the caller treats as "no filter".
   */
  java.util.Set<UUID> parseSelectedRepoIds(String json) {
    if (json == null || json.isBlank() || "[]".equals(json.trim())) return java.util.Set.of();
    try {
      JsonNode node = objectMapper.readTree(json);
      if (!node.isArray()) return java.util.Set.of();
      java.util.Set<UUID> out = new java.util.LinkedHashSet<>();
      for (JsonNode el : node) {
        String s = el.asText(null);
        if (s == null || s.isBlank()) continue;
        try {
          out.add(UUID.fromString(s));
        } catch (IllegalArgumentException ignored) {
          // Not a UUID — skip rather than throw; legacy rows
          // could have any shape.
        }
      }
      return out;
    } catch (Exception e) {
      log.debug("[R-324] parseSelectedRepoIds failed for input '{}': {}", json, e.getMessage());
      return java.util.Set.of();
    }
  }

  ExecutionPlan parsePlan(String raw) throws Exception {
    String json = raw == null ? "{}" : raw.trim();
    // Strip fenced code blocks if the model wrapped the response
    if (json.startsWith("```")) {
      int nl = json.indexOf('\n');
      if (nl > 0) json = json.substring(nl + 1);
      if (json.endsWith("```")) json = json.substring(0, json.length() - 3);
    }
    JsonNode tree = objectMapper.readTree(json);
    List<SolutionSpec> specs = new ArrayList<>();
    JsonNode solsNode = tree.path("solutions");
    int seq = 0;
    for (JsonNode n : solsNode) {
      seq++;
      specs.add(
          new SolutionSpec(
              n.path("sequenceNumber").asInt(seq),
              n.path("title").asText("Solution " + seq),
              n.path("description").asText(""),
              n.path("repoId").asText(""),
              n.path("repoName").asText(""),
              asList(n.path("targetFiles")),
              asIntList(n.path("dependsOn")),
              n.path("estimatedTokens").asLong(30_000L),
              n.path("complexity").asText("MEDIUM")));
    }
    List<DependencyEdge> edges = new ArrayList<>();
    java.util.Set<String> seenEdges = new java.util.HashSet<>();
    for (SolutionSpec spec : specs) {
      if (spec.dependsOn() == null) continue;
      for (Integer upstream : spec.dependsOn()) {
        if (upstream == null) continue;
        addDependencyEdge(edges, seenEdges, upstream, spec.sequenceNumber());
      }
    }
    for (JsonNode n : tree.path("dependencyEdges")) {
      addDependencyEdge(edges, seenEdges, n.path("from").asInt(), n.path("to").asInt());
    }
    List<FileConflict> conflicts = conflictDetector.detectConflicts(specs);
    long totalTok = specs.stream().mapToLong(SolutionSpec::estimatedTokens).sum();
    BigDecimal totalCost =
        BigDecimal.valueOf(totalTok)
            .multiply(new BigDecimal("0.00001"))
            .setScale(4, RoundingMode.HALF_UP);
    return new ExecutionPlan(specs, edges, conflicts, totalTok, totalCost);
  }

  private void addDependencyEdge(
      List<DependencyEdge> edges, java.util.Set<String> seenEdges, int from, int to) {
    if (from <= 0 || to <= 0 || from == to) return;
    String key = from + "->" + to;
    if (seenEdges.add(key)) {
      edges.add(new DependencyEdge(from, to));
    }
  }

  private void emit(String executionRunId, String type, String payload) {
    broadcaster.emit(
        "exec:" + executionRunId,
        new com.navneet.executespec.sse.RunEvent(
            type, executionRunId, null, payload, java.time.Instant.now()));
  }

  private String truncate(String s, int max) {
    if (s == null) return "";
    return s.length() > max ? s.substring(0, max) + "..." : s;
  }

  private List<String> asList(JsonNode n) {
    if (!n.isArray()) return List.of();
    List<String> out = new ArrayList<>();
    n.forEach(x -> out.add(x.asText()));
    return out;
  }

  private List<Integer> asIntList(JsonNode n) {
    if (!n.isArray()) return List.of();
    List<Integer> out = new ArrayList<>();
    n.forEach(x -> out.add(x.asInt()));
    return out;
  }
}
