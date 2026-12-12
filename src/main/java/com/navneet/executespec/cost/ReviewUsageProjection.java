package com.navneet.executespec.cost;

import com.navneet.executespec.reviewjob.ReviewBackgroundJobStore;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

/** Durable review publication uses exact job authority, never another JVM's empty accumulator. */
@Component
@RequiredArgsConstructor
public class ReviewUsageProjection {
  private final JdbcTemplate jdbc;

  public record Totals(Long inputTokens, Long outputTokens, Double costUsd) {
    public static Totals unknown() {
      return new Totals(null, null, null);
    }
  }

  public Totals forJob(ReviewBackgroundJobStore.Job job) {
    if (job == null
        || job.type() == null
        || job.subjectId() == null
        || job.executionContextId() == null
        || job.executionContextId().isBlank()
        || job.projectId() == null
        || job.projectId().isBlank()) return Totals.unknown();
    String runId =
        switch (job.type()) {
          case CODE_REVIEW -> "code-review-" + job.subjectId();
          case PR_REVIEW -> "pr-review-" + job.subjectId();
        };
    var row =
        jdbc.queryForMap(
            """
SELECT COUNT(*) AS attempts,
  COUNT(*) FILTER (WHERE u.id IS NULL OR u.attempt_status <> 'SUCCESS'
    OR u.provider_usage_raw_json->>'usage_reported'='0'
    OR (u.provider_usage_raw_json->>'usage_reported' IS NULL
      AND u.input_tokens=0 AND u.output_tokens=0 AND u.cache_read_tokens=0
      AND u.cache_write_tokens=0 AND u.reasoning_tokens=0)) AS unknown_usage,
  COUNT(*) FILTER (WHERE u.id IS NULL OR u.attempt_status <> 'SUCCESS'
    OR NOT (%s) OR (u.cost_usd=0 AND
      u.provider_usage_raw_json->>'usage_reported' IS DISTINCT FROM '1')) AS unknown_cost,
  COALESCE(SUM(u.input_tokens) FILTER (WHERE u.attempt_status='SUCCESS'),0) AS input_tokens,
  COALESCE(SUM(u.output_tokens) FILTER (WHERE u.attempt_status='SUCCESS'),0) AS output_tokens,
  COALESCE(SUM(u.cost_usd) FILTER (WHERE u.attempt_status='SUCCESS' AND (%s)),0) AS cost_usd
FROM llm_usage_attempt_intent i
LEFT JOIN run_step_usage u ON u.physical_attempt_id=i.physical_attempt_id
  AND u.llm_execution_context_id=i.llm_execution_context_id
  AND u.org_id IS NOT DISTINCT FROM i.org_id AND u.project_id=i.project_id
  AND u.run_id=i.run_id
WHERE i.llm_execution_context_id=? AND i.org_id IS NOT DISTINCT FROM ?
  AND i.project_id=? AND i.run_id=?
"""
                .formatted(SuccessfulCostEvidence.SQL_KNOWN, SuccessfulCostEvidence.SQL_KNOWN),
            job.executionContextId(),
            job.orgId(),
            job.projectId(),
            runId);
    if (((Number) row.get("attempts")).longValue() == 0) return Totals.unknown();
    boolean usageKnown = ((Number) row.get("unknown_usage")).longValue() == 0;
    boolean costKnown = ((Number) row.get("unknown_cost")).longValue() == 0;
    // A legacy all-zero record without presence evidence cannot establish a measured free call.
    double cost = ((Number) row.get("cost_usd")).doubleValue();
    return new Totals(
        usageKnown ? ((Number) row.get("input_tokens")).longValue() : null,
        usageKnown ? ((Number) row.get("output_tokens")).longValue() : null,
        costKnown && (usageKnown || cost > 0) ? cost : null);
  }
}
