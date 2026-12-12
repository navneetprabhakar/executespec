package com.navneet.executespec.codeintel;

import java.math.BigDecimal;

import com.navneet.executespec.executioncontext.LlmExecutionBudget;

/** Durable policy names are immutable. Allocate a new version for changed ceilings. */
public enum ArchitectureBudget {
  CONFIRMED_V1(1_000_000L),
  STANDARD_V1(1_120_000L);

  private final LlmExecutionBudget limits;

  ArchitectureBudget(long total) {
    limits = new LlmExecutionBudget(1_000_000L, 120_000L, total, BigDecimal.TEN, 64);
  }

  public LlmExecutionBudget limits() {
    return limits;
  }
}
