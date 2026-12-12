package com.navneet.executespec.compliance;

import java.time.Instant;

import com.navneet.executespec.state.repository.PipelineRunRepository;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

/**
 * RR-090 — the transactional DB half of GDPR erasure, split out of {@link DataRetentionService} so
 * the orchestrator's cancel-and-wait phases never hold a database transaction open across a sleep.
 *
 * <p>Every method here is its own short transaction: the {@code @Modifying} soft-delete needs one,
 * and the obligation upsert/clear must be atomic. Keeping them in a distinct Spring bean also means
 * the transaction proxy actually applies (a self-invocation from {@code DataRetentionService} would
 * bypass it).
 */
@Service
@RequiredArgsConstructor
public class ErasureObligationStore {

  private final PipelineRunRepository runRepository;
  private final org.springframework.jdbc.core.JdbcTemplate jdbc;

  /** Tombstones the user's terminal runs (GDPR right-to-erasure). Returns the count tombstoned. */
  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
  public int softDeleteTerminal(String userId) {
    return runRepository.softDeleteTerminalByUserId(
        userId, Instant.now(), PipelineRunRepository.TERMINAL_STATUSES);
  }

  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
  public java.util.UUID begin(String userId) {
    if (userId == null || userId.isBlank())
      throw new IllegalArgumentException("Missing erasure actor");
    var id = java.util.UUID.randomUUID();
    jdbc.query(
        "select pg_advisory_xact_lock(hashtextextended(?,0))", rs -> {}, "run-erasure:" + userId);
    jdbc.update(
        """
        insert into pending_erasure_obligation(user_id,attempt_id,last_reason)
        values (?,?,'Run settlement in progress')
        on conflict(user_id) do update set attempt_id=excluded.attempt_id, last_attempt_at=now(),
          attempts=pending_erasure_obligation.attempts+1,last_reason=excluded.last_reason
        """,
        userId,
        id);
    return id;
  }

  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
  public void recordObligation(
      String userId, java.util.UUID id, long liveRunsRemaining, String reason) {
    jdbc.update(
        "update pending_erasure_obligation set live_runs_remaining=?,last_reason=? where user_id=?"
            + " and attempt_id=?",
        liveRunsRemaining,
        reason,
        userId,
        id);
  }

  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
  public boolean clearObligation(String userId, java.util.UUID id) {
    return jdbc.update(
            """
delete from pending_erasure_obligation where user_id=? and attempt_id=?
  and not exists(select 1 from pipeline_run where created_by_user_id=? and deleted_at is null)
""",
            userId,
            id,
            userId)
        == 1;
  }
}
