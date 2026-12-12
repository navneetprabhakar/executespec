package com.navneet.executespec.execution.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.util.Optional;

import com.navneet.executespec.auth.repository.AppUserRepository;
import com.navneet.executespec.codeintel.ProjectArchitectureService;
import com.navneet.executespec.execution.entity.ExecutionRun;
import com.navneet.executespec.execution.repository.ExecutionRunRepository;
import com.navneet.executespec.repo.GitHubRepoService;
import com.navneet.executespec.sse.SseBroadcaster;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;

/** Delayed architecture work may publish only through its admitted phase identity. */
@ExtendWith(MockitoExtension.class)
class ExecutionOrchestratorTriggerAnalysisRetryTest {

  @Mock ExecutionRunRepository runRepo;
  @Mock com.navneet.executespec.execution.repository.ExecutionSolutionRepository solutionRepo;
  @Mock ProjectArchitectureService archService;
  @Mock com.navneet.executespec.codeintel.ProjectArchitectureJobService architectureJobs;
  @Mock com.navneet.executespec.project.repository.ProjectRepoRepository projectRepoRepo;
  @Mock com.navneet.executespec.project.service.ProjectRepoService projectRepoService;
  @Mock AppUserRepository appUserRepo;
  @Mock SolutionDependencyResolver depResolver;
  @Mock SolutionExecutionService solutionExecService;
  @Mock ExecutionBranchService branchService;
  @Mock SseBroadcaster broadcaster;
  @Mock GitHubRepoService gitHub;
  @Mock ExecutionPipelineSubmissionService v2Orchestrator;
  @Mock com.navneet.executespec.integration.RunLifecycleService runLifecycleService;
  @Mock com.navneet.executespec.project.pr.PullRequestRecordRepository prRecordRepo;
  @Mock ObjectProvider<com.navneet.executespec.folder.BootstrapService> bootstrapServiceProvider;
  @Mock com.navneet.executespec.state.repository.PipelineRunRepository pipelineRunRepo;
  @Mock ExecutionPlannerService plannerService;
  @Mock ExecutionCostAggregator costAggregator;
  // Use a real ExecutionRunCasUpdater wired to the runRepo mock so CAS
  // semantics (refetch + retry on optimistic lock) exercise the same
  // findById/save sequences the test assertions count.
  ExecutionRunCasUpdater runCas;

  @Mock ExecutionLaunchPhaseStore phases;
  ExecutionOrchestrator orchestrator;

  @org.junit.jupiter.api.BeforeEach
  void wireOrchestrator() {
    runCas = new ExecutionRunCasUpdater(runRepo);
    final ExecutionOrchestrator[] selfHolder = new ExecutionOrchestrator[1];
    orchestrator =
        new ExecutionOrchestrator(
            runRepo,
            solutionRepo,
            archService,
            projectRepoRepo,
            projectRepoService,
            appUserRepo,
            depResolver,
            solutionExecService,
            branchService,
            broadcaster,
            gitHub,
            v2Orchestrator,
            runLifecycleService,
            prRecordRepo,
            runCas,
            pipelineRunRepo,
            plannerService,
            costAggregator,
            // RR-343 — the production bean routes self-calls through the Spring @Async proxy; in a
            // plain unit test the "proxy" is the instance itself, so the calls stay synchronous and
            // the existing assertions still observe them.
            new org.springframework.beans.factory.ObjectProvider<ExecutionOrchestrator>() {
              @Override
              public ExecutionOrchestrator getObject() {
                return selfHolder[0];
              }
            },
            new com.navneet.executespec.integration.PipelineExecutorPool(),
            phases);
    selfHolder[0] = orchestrator;
    orchestrator.setArchitectureJobs(architectureJobs);
  }

  @Test
  void duplicateAdmissionDoesNotDispatchArchitectureWork() {
    when(phases.begin("exec-1", ExecutionLaunchPhaseStore.Phase.ANALYSING))
        .thenReturn(Optional.empty());
    orchestrator.triggerAnalysis("exec-1");
    verifyNoInteractions(architectureJobs, broadcaster);
  }

  @Test
  void delayedArchitectureCannotPublishAfterLosingPhaseOwnership() {
    var row = ExecutionRun.builder().id("exec-1").projectId("proj-1").createdBy("user-1").build();
    var claim =
        new ExecutionLaunchPhaseStore.Claim(
            "exec-1", java.util.UUID.randomUUID(), ExecutionLaunchPhaseStore.Phase.ANALYSING, row);
    when(phases.begin("exec-1", ExecutionLaunchPhaseStore.Phase.ANALYSING))
        .thenReturn(Optional.of(claim));
    var docId = java.util.UUID.randomUUID();
    when(architectureJobs.requestAndAwaitArchitectureId("proj-1", "user-1")).thenReturn(docId);
    when(archService.findById(docId))
        .thenReturn(
            Optional.of(
                com.navneet.executespec.codeintel.entity.ProjectArchitectureDoc.builder()
                    .content("synthetic architecture")
                    .build()));
    when(phases.complete(eq(claim), any())).thenReturn(false);
    orchestrator.triggerAnalysis("exec-1");
    verify(broadcaster, times(1)).emit(anyString(), any());
    verify(phases).complete(eq(claim), any());
  }

  @Test
  void failureCannotAbortAReplacementPhase() {
    var row = ExecutionRun.builder().id("exec-1").projectId("proj-1").createdBy("user-1").build();
    var claim =
        new ExecutionLaunchPhaseStore.Claim(
            "exec-1", java.util.UUID.randomUUID(), ExecutionLaunchPhaseStore.Phase.ANALYSING, row);
    when(phases.begin("exec-1", ExecutionLaunchPhaseStore.Phase.ANALYSING))
        .thenReturn(Optional.of(claim));
    when(architectureJobs.requestAndAwaitArchitectureId("proj-1", "user-1"))
        .thenThrow(new IllegalStateException("synthetic failure"));
    when(phases.complete(eq(claim), any())).thenReturn(false);
    orchestrator.triggerAnalysis("exec-1");
    verify(broadcaster, times(1)).emit(anyString(), any());
  }
}
