package com.navneet.executespec.state.repository;

import java.time.Instant;

import com.navneet.executespec.state.entity.PipelineRun;

import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.NoRepositoryBean;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

/** Narrow compare-and-set operations for run recovery ownership and terminal settlement. */
@NoRepositoryBean
public interface PipelineRunRecoveryQueries extends Repository<PipelineRun, String> {
  /**
   * Atomically claim one crash-recovery attempt.
   *
   * <p>The boot scanner can run concurrently on two JVMs during a rolling restart. A
   * read-modify-write of {@code resume_attempts} lets both instances dispatch the same run. The
   * compare-and-set below makes the attempt counter the durable recovery lease: only one caller can
   * advance it, and a recent execution heartbeat protects a still-live worker from being mistaken
   * for a crashed one.
   */
  @Modifying
  @Transactional
  @Query(
      "UPDATE PipelineRun r SET r.resumeAttempts = :nextAttempt, r.resumedAt = :resumedAt, "
          + "r.executingInstance = :instanceId, r.executionHeartbeat = :resumedAt "
          + "WHERE r.runId = :runId "
          + "AND r.status IN ('PLANNING', 'WORKING', 'REVIEWING') "
          + "AND (r.resumeAttempts = :expectedAttempt "
          + "     OR (r.resumeAttempts IS NULL AND :expectedAttempt = 0)) "
          + "AND (r.executionHeartbeat IS NULL OR r.executionHeartbeat < :staleBefore)")
  int claimCrashResume(
      @Param("runId") String runId,
      @Param("expectedAttempt") int expectedAttempt,
      @Param("nextAttempt") int nextAttempt,
      @Param("resumedAt") Instant resumedAt,
      @Param("staleBefore") Instant staleBefore,
      @Param("instanceId") String instanceId);

  /** Fail only the exact recovery snapshot; never merge a detached scanner row. */
  @Modifying
  @Transactional
  @Query(
      "UPDATE PipelineRun r SET r.status = 'FAILED', r.statusReason = 'STARTUP_RECOVERY_FAILED',"
          + " r.failureReason = :reason, r.completedAt = :now, r.currentGate = NULL WHERE r.runId ="
          + " :runId AND r.status = :status AND r.status IN ('PLANNING','WORKING','REVIEWING') AND"
          + " r.executingInstance IS NOT DISTINCT FROM :owner AND r.executionHeartbeat IS NOT"
          + " DISTINCT FROM :heartbeat AND COALESCE(r.resumeAttempts, 0) = :attempts")
  int failRecoveryCandidate(
      @Param("runId") String runId,
      @Param("status") String status,
      @Param("owner") String owner,
      @Param("heartbeat") Instant heartbeat,
      @Param("attempts") int attempts,
      @Param("reason") String reason,
      @Param("now") Instant now);
}
