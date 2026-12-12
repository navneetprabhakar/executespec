package com.navneet.executespec.codereview;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import com.navneet.executespec.codereview.entity.CodeReviewScan;
import com.navneet.executespec.codereview.repository.*;
import com.navneet.executespec.cost.*;
import com.navneet.executespec.reviewjob.ReviewBackgroundJobStore;
import com.navneet.executespec.sse.SseBroadcaster;

import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class CodeReviewDurableUsageTest {
  @Mock CodeReviewScanRepository scanRepo;
  @Mock CodeReviewIssueRepository issueRepo;
  @Mock RunCostTracker costTracker;
  @Mock SseBroadcaster broadcaster;
  @Mock ReviewBackgroundJobStore reviewJobStore;
  @Mock ReviewUsageProjection usageProjection;
  @InjectMocks CodeReviewService service;

  static Stream<ReviewUsageProjection.Totals> totals() {
    return Stream.of(
        new ReviewUsageProjection.Totals(123L, 45L, .23), ReviewUsageProjection.Totals.unknown());
  }

  @ParameterizedTest
  @MethodSource("totals")
  void stagedPublicationUsesDurableEvidenceInsteadOfEmptyJvmState(
      ReviewUsageProjection.Totals totals) {
    UUID id = UUID.randomUUID();
    var row =
        CodeReviewScan.builder()
            .id(id)
            .projectId("synthetic-project")
            .repoFullName("synthetic/repo")
            .scannedSha("a".repeat(40))
            .startedAt(Instant.now())
            .build();
    when(scanRepo.findById(id)).thenReturn(java.util.Optional.of(row));
    var job =
        com.navneet.executespec.reviewjob.ReviewJobFixtures.job(
            ReviewBackgroundJobStore.Type.CODE_REVIEW,
            id,
            "synthetic-project",
            "synthetic-org",
            "synthetic-context");
    var lease =
        new ReviewBackgroundJobStore.Lease(
            job, "synthetic-owner", 1, Instant.now().plusSeconds(60));
    when(reviewJobStore.complete(lease)).thenReturn(true);
    when(usageProjection.forJob(job)).thenReturn(totals);
    service.publishDurableResult(
        lease,
        new CodeReviewService.DurableCodeReviewResult(
            new SemgrepRunner.ScanResult(false, List.of(), 0, "synthetic", 1),
            new CodeReviewAgent.AgentResult(
                "synthetic", List.of(), List.of(), 1, "synthetic", "synthetic"),
            0,
            0,
            CodeReviewAgent.ScanCoverage.COMPLETE,
            1));
    assertThat(row.getCostUsd()).isEqualTo(totals.costUsd());
    assertThat(row.getTotalInputTokens()).isEqualTo(totals.inputTokens());
    assertThat(row.getTotalOutputTokens()).isEqualTo(totals.outputTokens());
    if (totals.costUsd() == null)
      assertThat(row.getReportMarkdown()).contains("Cost unavailable").doesNotContain("$0.00");
    else assertThat(row.getReportMarkdown()).contains("$0.23");
    verify(costTracker, never()).snapshot(anyString());
    var order = inOrder(reviewJobStore, usageProjection);
    order.verify(reviewJobStore).requireLiveLeaseForUpdate(lease);
    order.verify(usageProjection).forJob(job);
    order.verify(reviewJobStore).complete(lease);
  }
}
