package com.navneet.executespec.state.repository;

import java.time.Instant;

import com.navneet.executespec.state.entity.PipelineRun;

import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.NoRepositoryBean;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

/** Narrow lifecycle mutations preserve independently written usage, evidence and cancellation. */
@NoRepositoryBean
public interface PipelineRunLifecycleQueries extends Repository<PipelineRun, String> {
  @Modifying
  @Transactional
  @Query(
      "UPDATE PipelineRun r SET r.status = :next WHERE r.runId = :runId AND r.status = :expected"
          + " AND r.status NOT IN ('CANCELLED','ABORTED','COMPLETE','FAILED','PARTIAL','PAUSED')")
  int transitionActiveStatus(
      @Param("runId") String runId, @Param("expected") String expected, @Param("next") String next);

  @Modifying
  @Transactional
  @Query(
      "UPDATE PipelineRun r SET r.status = 'PAUSED', r.pauseRequested = true, r.pausedAt = :now,"
          + " r.pauseCount = r.pauseCount + 1 WHERE r.runId = :runId AND r.status IN"
          + " ('WORKING','REVIEWING')")
  int claimPause(@Param("runId") String runId, @Param("now") Instant now);

  @Modifying
  @Transactional
  @Query(
      "UPDATE PipelineRun r SET r.status = 'WORKING', r.pauseRequested = false, r.resumedAt = :now"
          + " WHERE r.runId = :runId AND r.status = 'PAUSED'")
  int claimPausedResume(@Param("runId") String runId, @Param("now") Instant now);

  @Modifying
  @Transactional
  @Query(
      "UPDATE PipelineRun r SET r.failureReason = :reason WHERE r.runId = :runId AND"
          + " r.failureReason IS NULL AND r.status NOT IN"
          + " ('CANCELLED','ABORTED','COMPLETE','FAILED','PARTIAL')")
  int annotateActiveHalt(@Param("runId") String runId, @Param("reason") String reason);

  @Modifying
  @Transactional
  @Query(
      "UPDATE PipelineRun r SET r.status = 'REVIEWING', r.statusReason = NULL, r.completedAt ="
          + " NULL, r.reviewJson = NULL, r.reviewAttemptId = :attempt WHERE r.runId = :runId AND"
          + " r.status = :expected AND r.status IN ('COMPLETE','PARTIAL','FAILED') AND"
          + " r.completedAt IS NOT DISTINCT FROM :completedAt")
  int claimReviewAttempt(
      @Param("runId") String runId,
      @Param("expected") String expected,
      @Param("completedAt") Instant completedAt,
      @Param("attempt") java.util.UUID attempt);

  @Modifying
  @Transactional
  @Query(
      "UPDATE PipelineRun r SET r.status = :status, r.statusReason = :reason, r.completedAt = :now"
          + " WHERE r.runId = :runId AND r.status = 'REVIEWING' AND r.reviewAttemptId = :attempt")
  int settleReviewStatus(
      @Param("runId") String runId,
      @Param("status") String status,
      @Param("reason") String reason,
      @Param("now") Instant now,
      @Param("attempt") java.util.UUID attempt);
}
