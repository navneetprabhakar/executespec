package com.navneet.executespec.execution.repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import com.navneet.executespec.execution.entity.ExecutionRun;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface ExecutionRunRepository extends JpaRepository<ExecutionRun, String> {
  @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT e FROM ExecutionRun e WHERE e.id=:id")
  Optional<ExecutionRun> findForPhaseUpdate(@Param("id") String id);

  /**
   * Default list query. Kept as-is for callers that only need ExecutionRun column fields (fast
   * path). UI endpoints that render nested solution data should use {@link #findListByProjectId}
   * instead to avoid N+1.
   */
  Page<ExecutionRun> findByProjectIdAndDeletedAtIsNullOrderByCreatedAtDesc(
      String projectId, Pageable pageable);

  /**
   * v2.5.2 — list-mode fetch with solutions pre-joined so the Launches list (which renders
   * per-solution summary) doesn't fire one query per row.
   *
   * <p>We intentionally only join {@code solutions} here — not {@code solutions.repoMappings}.
   * Hibernate cannot JOIN FETCH two List-typed collections in one query
   * (MultipleBagFetchException). The repoMappings are loaded lazily per-solution during DTO mapping
   * under OSIV. Trade-off: (N solutions) queries for repo mappings vs. rewriting both associations
   * to Set — which would require entity-level changes and test coverage that isn't worth the
   * marginal savings on the Launches list (typically < 20 solutions per page). {@code dependencies}
   * stays lazy.
   */
  @EntityGraph(attributePaths = {"solutions"})
  @Query(
      "SELECT e FROM ExecutionRun e WHERE e.projectId = :projectId "
          + "AND e.deletedAt IS NULL ORDER BY e.createdAt DESC")
  Page<ExecutionRun> findListByProjectId(@Param("projectId") String projectId, Pageable pageable);

  /**
   * v2.5.2 — detail fetch for a single ExecutionRun with solutions joined. Used by {@code GET
   * /api/executions/{id}} so the page renders in one round-trip. {@code repoMappings} loaded lazily
   * during DTO mapping (see note on {@link #findListByProjectId}).
   */
  @EntityGraph(attributePaths = {"solutions"})
  @Query("SELECT e FROM ExecutionRun e WHERE e.id = :id")
  Optional<ExecutionRun> findDetailById(@Param("id") String id);

  @Query(
      "SELECT e FROM ExecutionRun e "
          // RR-345 — PARTIAL is terminal; a PARTIAL launch must not be reconciled to FAILED by the
          // stale-launch sweep.
          + "WHERE e.status NOT IN ('COMPLETE', 'PARTIAL', 'FAILED', 'CANCELLED', 'ABORTED') "
          // Approved-solution launches have their own observer recovery. Feeding a launch with a
          // RUNNING/RECONCILING solution into executeApprovedPlan would skip that solution and
          // derive a false terminal failure while its canonical child is still running.
          + "AND NOT (e.status = 'EXECUTING' AND e.pipelineRunId IS NULL AND EXISTS ("
          + "  SELECT 1 FROM ExecutionSolution s WHERE s.executionRun.id = e.id "
          + "  AND s.status IN ('RUNNING', 'RECONCILING')"
          + ")) "
          + "AND e.updatedAt < :cutoff")
  List<ExecutionRun> findStaleNonTerminal(@Param("cutoff") Instant cutoff);

  /**
   * Recovery candidates for the legacy approved-solution path. Kept separate from {@link
   * #findStaleNonTerminal(Instant)} because these launches must re-arm their canonical child
   * observers before normal layer execution can resume.
   */
  @Query(
      "SELECT e FROM ExecutionRun e WHERE e.status = 'EXECUTING' "
          + "AND e.pipelineRunId IS NULL AND e.updatedAt < :cutoff AND EXISTS ("
          + "  SELECT 1 FROM ExecutionSolution s WHERE s.executionRun.id = e.id "
          + "  AND s.status IN ('RUNNING', 'RECONCILING')"
          + ")")
  List<ExecutionRun> findStaleApprovedSolutionExecutions(@Param("cutoff") Instant cutoff);

  /**
   * V315 (RR-905) — atomically claim boot-recovery ownership of one interrupted launch.
   *
   * <p>This is the fence that stops every instance in a rolling deploy or a scaled-out fleet from
   * re-dispatching the same {@code EXECUTING} launch simultaneously. Exactly one caller can advance
   * {@code recovery_attempts} from the value it observed; the others see {@code 0} rows updated and
   * must not touch the launch. A live {@code recovery_heartbeat} additionally protects an instance
   * that is already recovering the row from being taken over, and the attempt cap stops a launch
   * from being recovered forever across repeated crashes.
   *
   * <p>{@code version} is bumped in the same statement so a concurrently-loaded stale entity cannot
   * write the lease columns back to their pre-claim values.
   *
   * @return 1 when this caller owns the recovery, 0 when it lost or is ineligible
   */
  @Modifying
  @Transactional
  @Query(
      "UPDATE ExecutionRun e SET e.recoveryAttempts = :nextAttempt, "
          + "e.recoveringInstance = :instanceId, e.recoveryHeartbeat = :now, "
          + "e.version = e.version + 1 "
          + "WHERE e.id = :id AND e.status = 'EXECUTING' "
          + "AND (e.recoveryAttempts = :expectedAttempt "
          + "     OR (e.recoveryAttempts IS NULL AND :expectedAttempt = 0)) "
          + "AND (e.recoveryHeartbeat IS NULL OR e.recoveryHeartbeat < :staleBefore)")
  int claimBootRecovery(
      @Param("id") String id,
      @Param("expectedAttempt") int expectedAttempt,
      @Param("nextAttempt") int nextAttempt,
      @Param("now") Instant now,
      @Param("staleBefore") Instant staleBefore,
      @Param("instanceId") String instanceId);

  /** Refresh a boot-recovery lease only while the same instance still owns the execution. */
  @Modifying
  @Transactional
  @Query(
      "UPDATE ExecutionRun e SET e.recoveryHeartbeat = :now, e.version = e.version + 1 "
          + "WHERE e.id = :id AND e.status = 'EXECUTING' "
          + "AND e.recoveringInstance = :instanceId")
  int heartbeatBootRecovery(
      @Param("id") String id, @Param("instanceId") String instanceId, @Param("now") Instant now);

  /**
   * v2.5.7 — count non-terminal executions for a project. Used to gate {@code POST
   * /api/projects/{id}/executions} so a project can only have one active Launch at a time (avoids
   * concurrent multi-repo conflicts).
   */
  @Query(
      "SELECT COUNT(e) FROM ExecutionRun e WHERE e.projectId = :projectId "
          + "AND e.deletedAt IS NULL "
          + "AND e.status NOT IN ('COMPLETE', 'FAILED', 'CANCELLED', 'ABORTED')")
  long countActiveByProjectId(@Param("projectId") String projectId);

  /**
   * B4 (audit 2026-05-29) — project lifetime Launch $ + token totals as DB SUMs, replacing the
   * dashboard's findByProjectIdAndDeletedAtIsNull(... 2000)-then-stream heap scan.
   */
  // Plain SUM (no COALESCE-literal coercion on a BigDecimal column) — null on zero rows, handled
  // at the call site.
  @Query(
      "SELECT SUM(e.totalCostUsd) FROM ExecutionRun e "
          + "WHERE e.projectId = :pid AND e.deletedAt IS NULL")
  BigDecimal sumTotalCostUsdByProjectId(@Param("pid") String projectId);

  @Query(
      "SELECT COALESCE(SUM(COALESCE(e.totalActualTokens, 0)), 0) FROM ExecutionRun e "
          + "WHERE e.projectId = :pid AND e.deletedAt IS NULL")
  Long sumTotalActualTokensByProjectId(@Param("pid") String projectId);

  /**
   * B5 (audit 2026-05-29) — find the Launch linked to a V2 pipeline run, for the event-driven
   * terminal-mirror listener (replaces waiting on the per-launch poll). findFirst (1:1 in practice;
   * newest-first defends against any legacy duplicate link).
   */
  Optional<ExecutionRun> findFirstByPipelineRunIdOrderByCreatedAtDesc(String pipelineRunId);

  /**
   * v2.5.7 — returns the full active ExecutionRun rows so the controller can craft a specific 409
   * message naming the blocking run and its actual status.
   */
  @Query(
      "SELECT e FROM ExecutionRun e WHERE e.projectId = :projectId "
          + "AND e.deletedAt IS NULL "
          + "AND e.status NOT IN ('COMPLETE', 'FAILED', 'CANCELLED', 'ABORTED') "
          + "ORDER BY e.createdAt DESC")
  List<ExecutionRun> findActiveByProjectId(@Param("projectId") String projectId);

  /** v2.5.8 — per-user $ spent on Launches in a billing period. */
  @Query(
      "SELECT COALESCE(SUM(e.totalCostUsd), 0.0) FROM ExecutionRun e "
          + "WHERE e.createdBy = :userId AND e.createdAt >= :since AND e.deletedAt IS NULL")
  Double sumTotalCostByUserAndSince(@Param("userId") String userId, @Param("since") Instant since);

  /** v2.5.8 — per-project $ spent on Launches (Project dashboard / FinOps). */
  @Query(
      "SELECT COALESCE(SUM(e.totalCostUsd), 0.0) FROM ExecutionRun e "
          + "WHERE e.projectId = :projectId AND e.deletedAt IS NULL")
  Double sumTotalCostByProject(@Param("projectId") String projectId);

  /** v2.5.8 — backfill helper: executions whose totals are zero but have completed solutions. */
  @Query(
      "SELECT e FROM ExecutionRun e WHERE (e.totalActualTokens = 0 OR e.totalActualTokens IS NULL) "
          + "AND e.status IN ('COMPLETE', 'PARTIAL') AND e.deletedAt IS NULL")
  List<ExecutionRun> findCompletedWithZeroTotals();
}
