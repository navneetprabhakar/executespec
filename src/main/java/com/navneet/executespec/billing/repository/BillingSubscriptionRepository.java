package com.navneet.executespec.billing.repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.navneet.executespec.billing.entity.BillingSubscription;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface BillingSubscriptionRepository extends JpaRepository<BillingSubscription, UUID> {

  @Query(
      "SELECT s FROM BillingSubscription s WHERE s.userId = :userId AND s.status IN ('FREE',"
          + " 'ACTIVE', 'PAST_DUE', 'CANCELLING_AT_PERIOD_END')")
  Optional<BillingSubscription> findActiveByUserId(@Param("userId") String userId);

  /**
   * B-08 (audit, 2026-05-09) — bulk variant for the monthly-counter cron. Per-user {@code
   * findActiveByUserId} fired one SELECT per app_user row at midnight IST, which on a 50k-user DB
   * took the cron above the lock window. The cron now loads every active subscription in one SELECT
   * and matches in memory.
   */
  @Query(
      "SELECT s FROM BillingSubscription s WHERE s.status IN ('FREE', 'ACTIVE', 'PAST_DUE',"
          + " 'CANCELLING_AT_PERIOD_END')")
  List<BillingSubscription> findAllActiveOrPastDue();

  @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
  Optional<BillingSubscription> findByGatewaySubscriptionId(String gatewaySubscriptionId);

  @Query(
      "SELECT s.gatewayCustomerId FROM BillingSubscription s WHERE s.userId = :userId AND"
          + " s.gatewayCustomerId IS NOT NULL ORDER BY s.createdAt DESC LIMIT 1")
  Optional<String> findLatestCustomerIdByUserId(@Param("userId") String userId);

  @Query(
      "SELECT COUNT(s) FROM BillingSubscription s WHERE s.founderPricing = true AND s.status IN"
          + " ('ACTIVE', 'PAST_DUE')")
  long countActiveFounderSubscriptions();

  List<BillingSubscription> findByStatus(String status);

  /** Find ACTIVE subscriptions renewing within a given window (for renewal reminders). */
  @Query(
      "SELECT s FROM BillingSubscription s WHERE s.status = 'ACTIVE' AND s.currentPeriodEnd > :now"
          + " AND s.currentPeriodEnd < :threshold AND s.cancelAtPeriodEnd = false")
  List<BillingSubscription> findRenewingBefore(
      @Param("now") Instant now, @Param("threshold") Instant threshold);

  /**
   * Find cancelled subscriptions whose grace period has ended (currentPeriodEnd is in the past).
   */
  @Query(
      "SELECT s FROM BillingSubscription s WHERE s.status IN ('CANCELLED',"
          + " 'CANCELLING_AT_PERIOD_END') AND s.currentPeriodEnd < :now")
  List<BillingSubscription> findCancelledPastPeriodEnd(@Param("now") Instant now);

  /**
   * v2.6.0 — find active subscriptions on a given tier. Used by {@code
   * TierLifecycleService.executeSunsettingSideEffects} to enumerate subscribers who need their
   * renewal queued for cancel-at-period-end when a tier transitions to SUNSETTING.
   */
  @Query(
      "SELECT s FROM BillingSubscription s WHERE s.status IN ('ACTIVE', 'PAST_DUE',"
          + " 'CANCELLING_AT_PERIOD_END') "
          + "AND s.billingPlanId IN (SELECT p.id FROM BillingPlan p WHERE p.tier = :tier)")
  List<BillingSubscription> findActiveByTier(@Param("tier") String tier);

  /**
   * N2 (audit 2026-05-29) — single-org active-subscription lookup, replacing the {@code
   * AnalyticsService.findAll().stream().filter(orgId + status)} full-table scan. Mirrors {@link
   * #findActiveByUserId}. Returns a list (an org can carry more than one matching row); the caller
   * takes the first, preserving the prior {@code findFirst()} semantics.
   */
  @Query(
      "SELECT s FROM BillingSubscription s WHERE s.orgId = :orgId AND s.status IN ('FREE',"
          + " 'ACTIVE', 'PAST_DUE', 'CANCELLING_AT_PERIOD_END')")
  List<BillingSubscription> findActiveByOrgId(@Param("orgId") String orgId);

  /**
   * RR-517 — every other live subscription row for this user, excluding the one being retired.
   *
   * <p>The schema permits multiple subscription rows per user, so the period-end downgrade job must
   * be able to see a NEWER paid subscription before it erases the user's tier. {@link
   * #findActiveByUserId} cannot serve this: it returns a single {@code Optional} and includes the
   * {@code FREE} placeholder status.
   */
  @Query(
      "SELECT s FROM BillingSubscription s WHERE s.userId = :userId AND s.id is distinct from"
          + " :excludeId AND (s.status IN ('ACTIVE', 'PAST_DUE', 'CANCELLING_AT_PERIOD_END') or"
          + " (s.status='CANCELLED' and s.currentPeriodEnd>CURRENT_TIMESTAMP))")
  List<BillingSubscription> findOtherLiveByUserId(
      @Param("userId") String userId, @Param("excludeId") UUID excludeId);

  /** RR-517 — org-scoped counterpart of {@link #findOtherLiveByUserId}. */
  @Query(
      "SELECT s FROM BillingSubscription s WHERE s.orgId = :orgId AND s.id is distinct from"
          + " :excludeId AND (s.status IN ('ACTIVE', 'PAST_DUE', 'CANCELLING_AT_PERIOD_END') or"
          + " (s.status='CANCELLED' and s.currentPeriodEnd>CURRENT_TIMESTAMP))")
  List<BillingSubscription> findOtherLiveByOrgId(
      @Param("orgId") String orgId, @Param("excludeId") UUID excludeId);

  @Query(value = "select pg_try_advisory_xact_lock(hashtextextended(:scope,2))", nativeQuery = true)
  boolean tryEntitlementLock(@Param("scope") String scope);
}
