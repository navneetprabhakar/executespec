package com.navneet.executespec.harness;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

class TaskOutcomeEvidenceIdentityTest {
  @Test
  void continuationMergeKeepsRerunRecoveryIdentityWithoutChangingPublicJson() {
    TaskOutcome before = TaskOutcome.builder().taskId("T1").recoveryAttempt(1).build();
    TaskOutcome rerun =
        TaskOutcome.builder()
            .taskId("T1")
            .status(TaskOutcome.Status.SUCCESS)
            .recoveryAttempt(2)
            .build();
    TaskOutcome merged = BuildContinuationOutcomes.merge(before, rerun, null, null);
    assertThat(merged.recoveryAttempt()).isEqualTo(2);
    assertThat(merged.toBuilder().build().recoveryAttempt()).isEqualTo(2);
    assertThat(new ObjectMapper().valueToTree(merged).has("recoveryAttempt")).isFalse();
  }
}
