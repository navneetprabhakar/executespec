package com.navneet.executespec.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.navneet.executespec.agent.Plan;
import com.navneet.executespec.billing.cost.RunCostLogRepository;
import com.navneet.executespec.cost.RunCostTracker;
import com.navneet.executespec.harness.ExecutionResult;
import com.navneet.executespec.harness.TaskOutcome;
import com.navneet.executespec.sse.RunEvent;
import com.navneet.executespec.sse.SseBroadcaster;
import com.navneet.executespec.state.entity.AgentTask;
import com.navneet.executespec.state.entity.PipelineRun;
import com.navneet.executespec.state.repository.AgentTaskRepository;
import com.navneet.executespec.state.repository.PipelineRunRepository;

import org.junit.jupiter.api.Test;

class RunPersistenceWriterTest {

  private final PipelineRunRepository runRepo = mock(PipelineRunRepository.class);
  private final AgentTaskRepository taskRepo = mock(AgentTaskRepository.class);
  private final RunCostLogRepository costLogRepo = mock(RunCostLogRepository.class);
  private final SseBroadcaster broadcaster = mock(SseBroadcaster.class);

  private final RunPersistenceWriter writer =
      new RunPersistenceWriter(runRepo, taskRepo, costLogRepo, broadcaster, new ObjectMapper());

  @Test
  void compiledPlanReturnsTheExactJsonBytesStoredOnTheLegacyRun() {
    PipelineRun run = PipelineRun.builder().runId("run-plan").status("PLANNING").build();
    when(runRepo.findById("run-plan")).thenReturn(Optional.of(run));
    Plan plan =
        Plan.builder().planTitle("Exact plan").requirements(List.of()).tasks(List.of()).build();

    when(runRepo.updatePlanMetadata(
            eq("run-plan"), anyInt(), eq("PLANNING"), anyString(), isNull()))
        .thenReturn(1);
    RunPersistenceWriter.PersistedCompiledPlan persisted =
        writer.persistCompiledPlan("run-plan", plan);

    assertThat(persisted.exactPlanJson()).isNotBlank();
    verify(runRepo)
        .updatePlanMetadata(
            "run-plan", run.getPlanVersion(), "PLANNING", persisted.exactPlanJson(), null);
  }

  @Test
  void updateStatusDoesNotClobberCancelledRun() {
    PipelineRun run = PipelineRun.builder().runId("run-1").status("CANCELLED").build();
    when(runRepo.findById("run-1")).thenReturn(Optional.of(run));

    writer.updateStatus("run-1", "REVIEWING");

    assertThat(run.getStatus()).isEqualTo("CANCELLED");
    verify(runRepo, never()).save(any());
    verify(broadcaster, never()).emit(eq("run-1"), any(RunEvent.class));
  }

  @Test
  void updateStatusDoesNotClobberPausedRun() {
    PipelineRun run = PipelineRun.builder().runId("run-2").status("PAUSED").build();
    when(runRepo.findById("run-2")).thenReturn(Optional.of(run));

    writer.updateStatus("run-2", "REVIEWING");

    assertThat(run.getStatus()).isEqualTo("PAUSED");
    verify(runRepo, never()).save(any());
    verify(broadcaster, never()).emit(eq("run-2"), any(RunEvent.class));
  }

  @Test
  void updateStatusPersistsAndBroadcastsActiveRun() {
    PipelineRun run = PipelineRun.builder().runId("run-3").status("WORKING").build();
    when(runRepo.findById("run-3")).thenReturn(Optional.of(run));
    when(runRepo.transitionActiveStatus("run-3", "WORKING", "REVIEWING")).thenReturn(1);

    writer.updateStatus("run-3", "REVIEWING");

    verify(runRepo).transitionActiveStatus("run-3", "WORKING", "REVIEWING");
    verify(runRepo, never()).save(any());
    verify(broadcaster).emit(eq("run-3"), any(RunEvent.class));
  }

  @Test
  void lostStatusClaimDoesNotPublishTheRequestedState() {
    PipelineRun run = PipelineRun.builder().runId("run-race").status("WORKING").build();
    when(runRepo.findById("run-race")).thenReturn(Optional.of(run));
    when(runRepo.transitionActiveStatus("run-race", "WORKING", "REVIEWING")).thenReturn(0);
    writer.updateStatus("run-race", "REVIEWING");
    verify(broadcaster, never()).emit(eq("run-race"), any(RunEvent.class));
    verify(runRepo, never()).save(any());
  }

  @Test
  void usageFloorUsesAtomicNarrowUpdate() {
    RunCostTracker.Snapshot cost =
        new RunCostTracker.Snapshot(409_127, 14_706, 0, 372_736, 0.010256, 27);

    writer.raiseUsageFloor("run-cost", cost);

    verify(runRepo).raiseUsageTotalsToAtLeast("run-cost", 409_127, 14_706, 0.010256);
    verify(runRepo, never()).save(any());
  }

  @Test
  void aggregateWriteUsesRecoveryLockAndDoesNotClobberTerminalTask() {
    AgentTask recovered = AgentTask.builder().taskId("12345678_T1").status("COMPLETE").build();
    when(taskRepo.findByIdForUpdate("12345678_T1")).thenReturn(Optional.of(recovered));
    TaskOutcome lateFailure =
        TaskOutcome.builder().taskId("T1").status(TaskOutcome.Status.WORKER_FAILED).build();

    writer.applyExecutionResultToTasks(
        "12345678-run", ExecutionResult.builder().perTask(List.of(lateFailure)).build());

    assertThat(recovered.getStatus()).isEqualTo("COMPLETE");
    verify(taskRepo).findByIdForUpdate("12345678_T1");
    verify(taskRepo, never()).save(any(AgentTask.class));
  }

  @Test
  void aggregateWriteRepairsNonTerminalTaskAfterWorkerDiedBeforeFlush() {
    AgentTask interrupted = AgentTask.builder().taskId("12345678_T2").status("WORKING").build();
    when(taskRepo.findByIdForUpdate("12345678_T2")).thenReturn(Optional.of(interrupted));
    TaskOutcome failed =
        TaskOutcome.builder()
            .taskId("T2")
            .status(TaskOutcome.Status.WORKER_FAILED)
            .totalLatencyMs(12)
            .build();

    writer.applyExecutionResultToTasks(
        "12345678-run", ExecutionResult.builder().perTask(List.of(failed)).build());

    assertThat(interrupted.getStatus()).isEqualTo("FAILED");
    verify(taskRepo).findByIdForUpdate("12345678_T2");
    verify(taskRepo).save(interrupted);
  }
}
