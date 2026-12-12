package com.navneet.executespec.execution.service;

import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.navneet.executespec.execution.entity.*;
import com.navneet.executespec.execution.model.*;
import com.navneet.executespec.execution.repository.ExecutionSolutionRepository;
import com.navneet.executespec.project.entity.ProjectRepo;
import com.navneet.executespec.project.service.ProjectRepoService;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

/** Publishes the entire legacy plan graph inside the admitted launch phase transaction. */
@Service
@RequiredArgsConstructor
public class ExecutionPlanPublisher {
  private final ObjectMapper objectMapper;
  private final ExecutionSolutionRepository solutionRepo;
  private final ProjectRepoService projectRepos;
  private final com.navneet.executespec.project.repository.ProjectRepoLinkRepository links;

  @Transactional(propagation = Propagation.MANDATORY)
  public void publish(ExecutionRun freshRun, ExecutionPlan plan) {
    try {
      List<UUID> selected =
          freshRun.getSelectedRepoIds() == null
              ? List.of()
              : objectMapper.readValue(
                  freshRun.getSelectedRepoIds(),
                  new com.fasterxml.jackson.core.type.TypeReference<List<UUID>>() {});
      if (selected.isEmpty())
        selected =
            links.findByProjectId(freshRun.getProjectId()).stream()
                .map(com.navneet.executespec.project.entity.ProjectRepoLink::getRepoId)
                .toList();
      List<ProjectRepo> allowed =
          projectRepos.resolveForRunStrict(freshRun.getProjectId(), selected);
      freshRun.setExecutionPlan(objectMapper.writeValueAsString(plan));
      freshRun.setTotalEstimatedTokens(plan.totalEstimatedTokens());
      // Map sequenceNumber -> saved ExecutionSolution to wire dependency edges.
      Map<Integer, ExecutionSolution> bySeq = new java.util.HashMap<>();
      for (SolutionSpec spec : plan.solutions()) {
        UUID repoUuid = resolveRepository(spec, allowed);
        ExecutionSolution sol =
            ExecutionSolution.builder()
                .executionRun(freshRun)
                .sequenceNumber(spec.sequenceNumber())
                .title(spec.title())
                .description(spec.description())
                .status("QUEUED")
                .complexity(spec.complexity())
                .estimatedTokens(spec.estimatedTokens())
                .maxRetries(3)
                .build();
        sol = solutionRepo.save(sol);

        ExecutionSolutionRepo repoMap =
            ExecutionSolutionRepo.builder()
                .solution(sol)
                .repoId(repoUuid)
                .targetFiles(safeJson(spec.targetFiles()))
                .build();
        sol.setRepoMappings(new java.util.HashSet<>(java.util.List.of(repoMap)));
        // Re-save so the cascade actually persists the ExecutionSolutionRepo row.
        // Without this second save, `solution.repoMappings` exists in-memory only
        // and the downstream V2 clone sees repoId=null.
        sol = solutionRepo.save(sol);
        if (bySeq.put(spec.sequenceNumber(), sol) != null)
          throw new IllegalArgumentException("Duplicate solution sequence");
      }

      // v2.5.9 Bug #2 fix — LLMs routinely return duplicate dependency edges
      // (e.g. same {from, to} listed twice when multiple solutions share an
      // ancestor). The in-memory HashSet drops the dupe, but each save(to)
      // triggers a Hibernate flush that INSERTs duplicate rows into
      // execution_solution_dependency, violating the composite PK and
      // aborting the entire planning step. Dedupe upfront, then save ONCE
      // per affected solution.
      java.util.Set<String> seenEdges = new java.util.HashSet<>();
      java.util.Set<ExecutionSolution> dirty = new java.util.HashSet<>();
      for (DependencyEdge edge : plan.dependencyEdges()) {
        String key = edge.from() + "->" + edge.to();
        if (!seenEdges.add(key)) continue; // skip duplicate edge
        ExecutionSolution to = bySeq.get(edge.to());
        ExecutionSolution from = bySeq.get(edge.from());
        if (to == null || from == null)
          throw new IllegalArgumentException("Unknown dependency endpoint");
        if (to.getDependencies() == null) to.setDependencies(new java.util.HashSet<>());
        to.getDependencies().add(from);
        dirty.add(to);
      }
      // Batch the saves — one save per affected solution, not per-edge.
      for (ExecutionSolution s : dirty) solutionRepo.save(s);
    } catch (RuntimeException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new IllegalStateException("Plan graph serialization failed", failure);
    }
  }

  private UUID resolveRepository(SolutionSpec spec, List<ProjectRepo> allowed) {
    String requested = spec.repoId();
    if ((requested == null || requested.isBlank())
        && (spec.repoName() == null || spec.repoName().isBlank())
        && allowed.isEmpty()) return null;
    UUID parsedId = null;
    if (requested != null) {
      try {
        parsedId = UUID.fromString(requested);
      } catch (IllegalArgumentException nameInsteadOfId) {
        /* Exact names are supported below. */
      }
    }
    if (parsedId != null) {
      UUID id = parsedId;
      return allowed.stream()
          .filter(repo -> id.equals(repo.getId()))
          .findFirst()
          .orElseThrow(
              () ->
                  new IllegalArgumentException("Solution repository is outside the selected scope"))
          .getId();
    }
    List<ProjectRepo> matches =
        allowed.stream()
            .filter(
                repo ->
                    Objects.equals(repo.getId().toString(), requested)
                        || matchesName(repo.getGithubRepoFullName(), requested)
                        || matchesName(repo.getGithubRepoFullName(), spec.repoName()))
            .toList();
    if (matches.size() != 1)
      throw new IllegalArgumentException(
          "Solution repository is outside the selected scope or ambiguous");
    return matches.getFirst().getId();
  }

  private static boolean matchesName(String full, String requested) {
    if (full == null || requested == null || requested.isBlank()) return false;
    return full.equalsIgnoreCase(requested)
        || full.substring(full.lastIndexOf('/') + 1).equalsIgnoreCase(requested);
  }

  private String safeJson(Object value) throws com.fasterxml.jackson.core.JsonProcessingException {
    return objectMapper.writeValueAsString(value);
  }
}
