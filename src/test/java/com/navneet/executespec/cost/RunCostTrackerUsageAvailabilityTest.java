package com.navneet.executespec.cost;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.util.List;

import com.navneet.executespec.pricing.ModelPricingRepository;
import com.navneet.executespec.router.ModelResolver;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatResponse;

class RunCostTrackerUsageAvailabilityTest {
  private final RunCostTracker tracker =
      new RunCostTracker(mock(ModelPricingRepository.class), mock(ModelResolver.class));

  @Test
  void absentUsageCannotBecomeMeasuredZeroOrMutateLiveTotals() {
    var response = new ChatResponse(List.of(), ChatResponseMetadata.builder().build());
    assertThatThrownBy(() -> tracker.record("synthetic-run", "openai", "synthetic", response))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("usage unavailable");
    assertThat(tracker.liveSnapshot("synthetic-run")).isEmpty();
  }

  @Test
  void explicitlyMeasuredZeroRemainsAValidZero() {
    var response =
        new ChatResponse(
            List.of(), ChatResponseMetadata.builder().usage(new DefaultUsage(0, 0)).build());
    assertThat(tracker.record("synthetic-run", "openai", "synthetic", response).costUsd()).isZero();
    assertThat(tracker.snapshot("synthetic-run").calls()).isEqualTo(1);
  }

  @Test
  void normalizedPartialUsageCannotClaimMeasuredZero() {
    var response =
        new ChatResponse(
            List.of(),
            ChatResponseMetadata.builder()
                .usage(new DefaultUsage(0, 0))
                .keyValue("usage_reported", 0)
                .build());
    assertThatThrownBy(() -> tracker.record("synthetic-run", "gemini", "synthetic", response))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("usage unavailable");
    assertThat(tracker.liveSnapshot("synthetic-run")).isEmpty();
  }
}
