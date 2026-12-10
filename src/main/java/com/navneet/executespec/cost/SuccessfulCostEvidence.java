package com.navneet.executespec.cost;

/** Shared successful-attempt cost truth. Zero with consumed tokens is an unpriced lower bound. */
final class SuccessfulCostEvidence {
  static final String JPQL_KNOWN =
      "u.costUsd >= 0.0 and not (u.costUsd = 0.0 and "
          + "(u.inputTokens > 0 or u.outputTokens > 0 or u.cacheReadTokens > 0 "
          + "or u.cacheWriteTokens > 0 or u.reasoningTokens > 0))";
  static final String JPQL_UNKNOWN = "not (" + JPQL_KNOWN + ")";
  static final String SQL_KNOWN =
      "u.cost_usd >= 0 AND NOT (u.cost_usd = 0 AND "
          + "(u.input_tokens > 0 OR u.output_tokens > 0 OR u.cache_read_tokens > 0 "
          + "OR u.cache_write_tokens > 0 OR u.reasoning_tokens > 0))";

  private SuccessfulCostEvidence() {}

  static boolean known(RunStepUsage row) {
    return "SUCCESS".equalsIgnoreCase(row.getAttemptStatus())
        && row.getCostUsd() >= 0
        && !(row.getCostUsd() == 0
            && (row.getInputTokens() > 0
                || row.getOutputTokens() > 0
                || row.getCacheReadTokens() > 0
                || row.getCacheWriteTokens() > 0
                || row.getReasoningTokens() > 0));
  }
}
