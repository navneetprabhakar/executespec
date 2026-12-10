package com.navneet.executespec.reviewjob;

import java.util.UUID;

/** Synthetic immutable authority for review accounting and publication tests. */
public final class ReviewJobFixtures {
  private ReviewJobFixtures() {}

  public static ReviewBackgroundJobStore.Job job(
      ReviewBackgroundJobStore.Type type,
      UUID subject,
      String project,
      String org,
      String context) {
    return new ReviewBackgroundJobStore.Job(
        UUID.randomUUID(),
        type,
        subject,
        project,
        org,
        null,
        "synthetic-user",
        "synthetic-key",
        "synthetic-provider",
        "synthetic-model",
        context,
        "ORG",
        org,
        "{}",
        "{}",
        null,
        ReviewBackgroundJobStore.Status.RUNNING,
        1,
        3,
        null,
        "synthetic-owner",
        1,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }
}
