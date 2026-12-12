package com.navneet.executespec.project.pr;

import static org.assertj.core.api.Assertions.*;

import java.util.UUID;

import com.navneet.executespec.integration.ReservedPipelineRunStore;
import com.navneet.executespec.state.entity.PipelineRun;

import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

public final class CiDeliveryFixture {
  private CiDeliveryFixture() {}

  public static void verify(ApplicationContext context, JdbcTemplate jdbc) {
    var claims = context.getBean(CiFailureDeliveryClaimStore.class);
    var runs = context.getBean(ReservedPipelineRunStore.class);
    var rows = context.getBean(PullRequestRecordRepository.class);
    var pr =
        rows.saveAndFlush(
            PullRequestRecord.builder()
                .repoFullName("synthetic/ci")
                .prNumber(73)
                .runId("fixture")
                .prUrl("https://example.test/73")
                .build());
    String key = "CI_FAILURE:" + pr.getId();
    String sha = "a".repeat(40);
    var interrupted = claims.claim(key, pr.getId(), "fixture", sha, 1);
    claims.reconcileExpired();
    assertThat(claims.claim(key, pr.getId(), "fixture", sha, 1).outcome())
        .isEqualTo(CiFailureDeliveryClaimStore.Outcome.IN_PROGRESS);
    expire(jdbc, key);
    claims.reconcileExpired();
    claims.reconcileExpired();
    assertThat(
            jdbc.queryForObject(
                "select ci_auto_fix_attempts from pull_request_record where id=?",
                Integer.class,
                pr.getId()))
        .isZero();
    assertThat(claims.complete(interrupted, "never")).isFalse();
    var stale = claims.claim(key, pr.getId(), "fixture", sha, 1);
    expire(jdbc, key);
    var winner = claims.claim(key, pr.getId(), "fixture", sha, 1);
    assertThat(winner.acquired()).isTrue();
    String id = UUID.randomUUID().toString();
    assertThatThrownBy(
            () ->
                runs.withLinkedRun(
                    id,
                    () -> claims.bindAtInsert(stale, id, pr.getId(), sha),
                    () -> runs.insert(patch(id, key))))
        .hasStackTraceContaining("no longer owns");
    assertThat(
            jdbc.queryForObject(
                "select count(*) from pipeline_run where run_id=?", Integer.class, id))
        .isZero();
    runs.withLinkedRun(
        id,
        () -> claims.bindAtInsert(winner, id, pr.getId(), sha),
        () -> runs.insert(patch(id, key)));
    assertThat(claims.complete(winner, id)).isTrue();
    assertThat(claims.claim(key, pr.getId(), "fixture", sha, 1).runId()).isEqualTo(id);
    // Simulate an older writer committing its run before the separate binding transaction.
    jdbc.update(
        "update ci_failure_delivery_claim set"
            + " status='CLAIMED',run_id=null,completed_at=null,lease_expires_at=now()-interval '1"
            + " minute' where finding_key=?",
        key);
    claims.reconcileExpired();
    assertThat(claims.claim(key, pr.getId(), "fixture", sha, 1).runId()).isEqualTo(id);
    assertThat(
            jdbc.queryForObject(
                "select ci_auto_fix_attempts from pull_request_record where id=?",
                Integer.class,
                pr.getId()))
        .isOne();
  }

  private static void expire(JdbcTemplate jdbc, String key) {
    jdbc.update(
        "update ci_failure_delivery_claim set lease_expires_at=now()-interval '1 minute' where"
            + " finding_key=?",
        key);
  }

  private static PipelineRun patch(String id, String key) {
    return PipelineRun.builder()
        .runId(id)
        .runMode("PATCH")
        .status("PLANNING")
        .triggeredByFinding(key)
        .build();
  }
}
