package com.navneet.executespec.execution.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.navneet.executespec.execution.entity.*;
import com.navneet.executespec.execution.model.*;
import com.navneet.executespec.execution.repository.ExecutionSolutionRepository;
import com.navneet.executespec.project.entity.ProjectRepo;
import com.navneet.executespec.project.repository.ProjectRepoLinkRepository;
import com.navneet.executespec.project.service.ProjectRepoService;

import org.junit.jupiter.api.Test;

/** Graph construction checks; atomic publication and rollback are qualified against PostgreSQL. */
class ExecutionPlannerServicePersistPlanCasTest {
  private final ExecutionSolutionRepository solutions = mock(ExecutionSolutionRepository.class);
  private final ProjectRepoService repos = mock(ProjectRepoService.class);
  private final ExecutionPlanPublisher publisher =
      new ExecutionPlanPublisher(
          new ObjectMapper(), solutions, repos, mock(ProjectRepoLinkRepository.class));
  private final UUID repoId = UUID.randomUUID();

  @Test
  void publishesTheScopedSolutionAndItsMapping() {
    var row = fixture();
    when(solutions.save(any())).thenAnswer(call -> call.getArgument(0));
    publisher.publish(row, plan(repoId.toString(), "api"));
    assertThat(row.getExecutionPlan()).contains("Solution 1");
    verify(solutions, times(2)).save(any());
  }

  @Test
  void foreignRepositoryIdCannotBeLaunderedThroughAnAllowedName() {
    var row = fixture();
    assertThatThrownBy(() -> publisher.publish(row, plan(UUID.randomUUID().toString(), "api")))
        .isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(solutions);
  }

  @Test
  void exactRepositoryNameRemainsSupported() {
    var row = fixture();
    when(solutions.save(any())).thenAnswer(call -> call.getArgument(0));
    publisher.publish(row, plan("synthetic/api", "api"));
    verify(solutions, times(2))
        .save(
            argThat(
                s ->
                    s.getRepoMappings() != null
                        && s.getRepoMappings().stream()
                            .allMatch(r -> repoId.equals(r.getRepoId()))));
  }

  private ExecutionRun fixture() {
    var row =
        ExecutionRun.builder()
            .id("exec-1")
            .projectId("project-1")
            .status("PLANNING")
            .selectedRepoIds("[\"" + repoId + "\"]")
            .build();
    when(repos.resolveForRunStrict("project-1", List.of(repoId)))
        .thenReturn(
            List.of(ProjectRepo.builder().id(repoId).githubRepoFullName("synthetic/api").build()));
    return row;
  }

  private ExecutionPlan plan(String repo, String name) {
    return new ExecutionPlan(
        List.of(
            new SolutionSpec(
                1, "Solution 1", "do thing", repo, name, List.of(), List.of(), 1000L, "MEDIUM")),
        List.of(),
        List.of(),
        1000L,
        new BigDecimal("0.01"));
  }
}
