package com.navneet.executespec.integration;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

import com.navneet.executespec.config.AgentProperties;
import com.navneet.executespec.report.ValidationReportRepository;
import com.navneet.executespec.sse.SseBroadcaster;
import com.navneet.executespec.state.entity.PipelineRun;
import com.navneet.executespec.state.repository.PipelineRunRepository;
import com.navneet.executespec.tool.ExecutionContext;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockMakers;
import org.springframework.test.util.ReflectionTestUtils;

class RunLifecycleReviewAdmissionTest {
  @TempDir Path workspace;
  final PipelineRunRepository runs = mock(PipelineRunRepository.class);
  final ValidationReportRepository reports = mock(ValidationReportRepository.class);
  final RunLlmOperationLifecycleService operations = mock(RunLlmOperationLifecycleService.class);
  final RunControlPort control = mock(RunControlPort.class);
  final ExecutorService executor = mock(ExecutorService.class);
  final RunLifecycleService service = mock(RunLifecycleService.class, CALLS_REAL_METHODS);
  final RunLlmOperationLifecycleService.PhaseLease lease =
      mock(
          RunLlmOperationLifecycleService.PhaseLease.class,
          withSettings().mockMaker(MockMakers.INLINE));

  @BeforeEach
  void prepare() throws Exception {
    Files.createDirectory(workspace.resolve("run-review"));
    AgentProperties properties = new AgentProperties();
    properties.setWorkspace(workspace.toString());
    var pool = mock(PipelineExecutorPool.class);
    when(pool.executor()).thenReturn(executor);
    ReflectionTestUtils.setField(service, "runRepo", runs);
    ReflectionTestUtils.setField(service, "validationReportRepository", reports);
    ReflectionTestUtils.setField(service, "runOperationLifecycle", operations);
    ReflectionTestUtils.setField(service, "agentProps", properties);
    ReflectionTestUtils.setField(service, "pool", pool);
    ReflectionTestUtils.setField(service, "controlPort", control);
    ReflectionTestUtils.setField(service, "broadcaster", mock(SseBroadcaster.class));
    var run =
        PipelineRun.builder()
            .runId("run-review")
            .status("COMPLETE")
            .aiProvider("OPENAI")
            .reviewerModel("synthetic")
            .build();
    when(runs.findById("run-review")).thenReturn(Optional.of(run));
    var context = new ExecutionContext("run-review", "__root__", workspace.resolve("run-review"));
    doReturn(context).when(service).durableRunRootContext(eq("run-review"), any(Path.class));
    when(operations.beginReviewRetry(context, "run-review", "OPENAI", "synthetic"))
        .thenReturn(lease);
  }

  @Test
  void lostAdmissionClosesOperationWithoutDeletingEvidenceOrDispatching() {
    when(runs.claimReviewAttempt(eq("run-review"), eq("COMPLETE"), isNull(), any(UUID.class)))
        .thenReturn(0);
    assertThatThrownBy(() -> service.reReview("run-review"))
        .isInstanceOf(IllegalStateException.class);
    verify(operations).fail(lease, "RE_REVIEW_DISPATCH_FAILED");
    verifyNoInteractions(reports, executor, control);
    verify(runs, never()).save(any());
  }

  @Test
  void rejectedSubmissionSettlesOnlyItsAttemptAndKeepsPriorEvidence() {
    when(runs.claimReviewAttempt(eq("run-review"), eq("COMPLETE"), isNull(), any(UUID.class)))
        .thenReturn(1);
    doThrow(new RejectedExecutionException("synthetic rejection")).when(executor).execute(any());
    assertThatThrownBy(() -> service.reReview("run-review"))
        .isInstanceOf(RejectedExecutionException.class);
    verify(runs)
        .settleReviewStatus(
            eq("run-review"), eq("PARTIAL"), eq("RE_REVIEW_FAILED"), any(), any(UUID.class));
    verify(operations).fail(lease, "RE_REVIEW_DISPATCH_FAILED");
    verify(control).putActiveRun(eq("run-review"), any());
    verify(control).removeActiveRun(eq("run-review"), any());
    verifyNoInteractions(reports);
    verify(runs, never()).save(any());
  }
}
