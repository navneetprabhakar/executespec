package com.navneet.executespec.billing.repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.navneet.executespec.billing.entity.BillingGatewayObligation;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

/** V310 — durable gateway obligations (RR-048 / RR-049 / RR-352 / RR-353). */
@Repository
public interface BillingGatewayObligationRepository
    extends JpaRepository<BillingGatewayObligation, UUID> {

  Optional<BillingGatewayObligation> findByIdempotencyKey(String idempotencyKey);

  /** Unresolved obligations, oldest first — the operator/retry view. */
  @Query(
      "SELECT o FROM BillingGatewayObligation o WHERE o.status IN ('PENDING', 'FAILED',"
          + " 'UNSUPPORTED') ORDER BY o.createdAt ASC")
  List<BillingGatewayObligation> findUnresolved();

  @Query(
      "SELECT o FROM BillingGatewayObligation o WHERE o.kind = :kind AND o.status IN ('PENDING',"
          + " 'FAILED', 'UNSUPPORTED') ORDER BY o.createdAt ASC")
  List<BillingGatewayObligation> findUnresolvedByKind(@Param("kind") String kind);

  List<BillingGatewayObligation> findBySubscriptionId(UUID subscriptionId);

  /**
   * Drainer candidate pool: retryable obligations that have not yet exhausted their attempt budget.
   * {@code UNSUPPORTED} is excluded on purpose — it means no automated gateway path exists, so it
   * is an operator task, not a retry candidate. Per-row backoff (skip rows touched too recently)
   * and dead-lettering are applied by the drainer; this only bounds the row set it examines.
   */
  @Query(
      "SELECT o FROM BillingGatewayObligation o WHERE o.status IN ('PENDING', 'FAILED') AND"
          + " o.attempts < :maxAttempts ORDER BY o.updatedAt ASC")
  List<BillingGatewayObligation> findRetryable(@Param("maxAttempts") int maxAttempts);

  /** Count unresolved obligations grouped by kind + status — backs the admin visibility surface. */
  @Query(
      "SELECT o.kind, o.status, COUNT(o) FROM BillingGatewayObligation o WHERE o.status IN"
          + " ('PENDING', 'FAILED', 'UNSUPPORTED') GROUP BY o.kind, o.status")
  List<Object[]> countUnresolvedByKindAndStatus();

  @Query(
      value = "select count(*) from pg_advisory_xact_lock(hashtextextended(:key,0))",
      nativeQuery = true)
  long lockCommand(@Param("key") String key);

  @org.springframework.data.jpa.repository.Modifying
  @Query(
      value =
          """
update billing_gateway_obligation set refund_owner=:owner,refund_expiry=now()+interval '5 minutes',updated_at=now()
where id=:id and kind='PRORATED_REFUND' and status in ('PENDING','FAILED')
and (refund_expiry is null or refund_expiry<=now()) and attempts<:limitCount
""",
      nativeQuery = true)
  int claimRefund(UUID id, UUID owner, int limitCount);

  @org.springframework.data.jpa.repository.Modifying
  @Query(
      value =
          """
update billing_gateway_obligation set refund_owner=null,refund_expiry=null,updated_at=now(),
status=case when cast(:ref as text) is null then 'FAILED' else 'SUCCEEDED' end,
external_ref=:ref,last_error=:error,attempts=attempts+1,
resolved_at=case when cast(:ref as text) is not null then now() end
where id=:id and refund_owner=:owner and refund_expiry>now() and status in ('PENDING','FAILED')
""",
      nativeQuery = true)
  int finishRefund(UUID id, UUID owner, String ref, String error);

  @org.springframework.data.jpa.repository.Modifying
  @Query(
      value =
          "update billing_gateway_obligation set"
              + " status='UNSUPPORTED',last_error=:detail,updated_at=now() where id=:id and"
              + " kind='PRORATED_REFUND' and status in ('PENDING','FAILED') and refund_owner is"
              + " null",
      nativeQuery = true)
  int holdUnclaimedRefund(UUID id, String detail);
}
