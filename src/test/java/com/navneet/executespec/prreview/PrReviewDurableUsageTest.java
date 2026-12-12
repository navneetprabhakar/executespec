package com.navneet.executespec.prreview;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import com.navneet.executespec.cost.*;
import com.navneet.executespec.prreview.entity.PrReview;
import com.navneet.executespec.prreview.repository.*;
import com.navneet.executespec.reviewjob.ReviewBackgroundJobStore;
import com.navneet.executespec.sse.SseBroadcaster;

import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class PrReviewDurableUsageTest {
  @Mock PrReviewRepository reviewRepo;
  @Mock PrReviewCommentRepository commentRepo;
  @Mock RunCostTracker costTracker;
  @Mock SseBroadcaster broadcaster;
  @Mock ReviewBackgroundJobStore reviewJobStore;
  @Mock ReviewUsageProjection usageProjection;
  @InjectMocks PrReviewService service;

  static Stream<ReviewUsageProjection.Totals> totals() {
    return Stream.of(
        new ReviewUsageProjection.Totals(123L, 45L, .23), ReviewUsageProjection.Totals.unknown());
  }

  @ParameterizedTest
  @MethodSource("totals")
  void stagedPublicationUsesDurableEvidenceInsteadOfEmptyJvmState(
      ReviewUsageProjection.Totals totals) {
    UUID id = UUID.randomUUID();
    var row = PrReview.builder().id(id).projectId("synthetic-project").build();
    when(reviewRepo.findById(id)).thenReturn(java.util.Optional.of(row));
    var job =
        com.navneet.executespec.reviewjob.ReviewJobFixtures.job(
            ReviewBackgroundJobStore.Type.PR_REVIEW,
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
        new PrReviewService.DurablePrReviewResult(
            new PrReviewAgent.AgentReview(
                "COMMENT", "synthetic", List.of(), 1, "synthetic", "synthetic"),
            1));
    assertThat(row.getCostUsd()).isEqualTo(totals.costUsd());
    assertThat(row.getTotalInputTokens()).isEqualTo(totals.inputTokens());
    assertThat(row.getTotalOutputTokens()).isEqualTo(totals.outputTokens());
    verify(costTracker, never()).snapshot(anyString());
    var order = inOrder(reviewJobStore, usageProjection);
    order.verify(reviewJobStore).requireLiveLeaseForUpdate(lease);
    order.verify(usageProjection).forJob(job);
    order.verify(reviewJobStore).complete(lease);
  }
}
