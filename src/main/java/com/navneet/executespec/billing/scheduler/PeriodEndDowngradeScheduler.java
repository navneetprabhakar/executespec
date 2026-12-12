package com.navneet.executespec.billing.scheduler;

import java.time.Instant;
import java.util.List;

import com.navneet.executespec.auth.repository.AppUserRepository;
import com.navneet.executespec.auth.repository.OrgRepository;
import com.navneet.executespec.billing.entity.BillingSubscription;
import com.navneet.executespec.billing.repository.BillingPlanRepository;
import com.navneet.executespec.billing.repository.BillingSubscriptionRepository;
import com.navneet.executespec.billing.service.EntitlementTransitionPolicy;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Downgrades cancelled subscriptions to FREE after the billing period ends.
 *
 * <p>Runs every 30 minutes. Finds all CANCELLED subscriptions whose {@code currentPeriodEnd} has
 * passed, then downgrades the associated user/org to FREE tier.
 *
 * <p>This ensures users retain access until their paid period expires (grace period) before being
 * downgraded.
 *
 * <p><b>RR-517 (paid-entitlement loss).</b> This job used to set the user (and optional org) to
 * FREE unconditionally for every expired CANCELLED row. Because the schema permits multiple
 * subscription rows per billing entity, a customer who cancelled one subscription and then
 * resubscribed or upgraded <i>before the old period ended</i> would have their newly-paid tier
 * erased the next time the stale row expired — losing access, seats and managed-AI entitlements
 * despite a valid current charge. The job now reconciles every live subscription for the billing
 * entity and downgrades only when no later paid source remains. The expired row is still marked
 * DOWNGRADED either way, so the job stays idempotent and does not re-examine the same row.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class PeriodEndDowngradeScheduler {

  private final BillingSubscriptionRepository subRepo;
  private final BillingPlanRepository planRepo;
  private final AppUserRepository userRepo;
  private final OrgRepository orgRepo;
  private final org.springframework.transaction.PlatformTransactionManager transactions;

  @Scheduled(cron = "0 */30 * * * *") // Every 30 minutes
  public void handlePeriodEndDowngrades() {
    List<BillingSubscription> expired = subRepo.findCancelledPastPeriodEnd(Instant.now());
    if (expired.isEmpty()) return;

    log.info(
        "[PeriodEndDowngrade] Found {} cancelled subscriptions past period end", expired.size());

    var tx = new org.springframework.transaction.support.TransactionTemplate(transactions);
    tx.setPropagationBehavior(
        org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    for (BillingSubscription sub : expired) {
      try {
        tx.executeWithoutResult(ignored -> recheckAndDowngrade(sub));
      } catch (Exception e) {
        log.error(
            "[PeriodEndDowngrade] Failed to downgrade sub {}: {}", sub.getId(), e.getMessage());
      }
    }
  }

  void recheckAndDowngrade(BillingSubscription snapshot) {
    if (!EntitlementTransitionPolicy.tryAcquire(subRepo, snapshot)) {
      log.info("Deferring period-end reconciliation for busy subscription {}", snapshot.getId());
      return;
    }
    var current = subRepo.findById(snapshot.getId()).orElse(null);
    if (current == null
        || !java.util.Objects.equals(snapshot.getUserId(), current.getUserId())
        || !java.util.Objects.equals(snapshot.getOrgId(), current.getOrgId())
        || !("CANCELLED".equals(current.getStatus())
            || "CANCELLING_AT_PERIOD_END".equals(current.getStatus()))
        || current.getCurrentPeriodEnd() == null
        || !current.getCurrentPeriodEnd().isBefore(Instant.now())) return;
    downgradeIfNoRemainingPaidSource(current);
  }

  void downgradeIfNoRemainingPaidSource(BillingSubscription sub) {
    EntitlementTransitionPolicy.projection(
            planRepo, subRepo.findOtherLiveByUserId(sub.getUserId(), sub.getId()), null)
        .applyUser(userRepo, sub.getUserId());
    if (sub.getOrgId() != null) {
      EntitlementTransitionPolicy.projection(
              planRepo, subRepo.findOtherLiveByOrgId(sub.getOrgId(), sub.getId()), null)
          .applyOrg(orgRepo, sub.getOrgId());
    }

    // Mark subscription as DOWNGRADED (terminal state)
    sub.setStatus("DOWNGRADED");
    sub.setUpdatedAt(Instant.now());
    subRepo.save(sub);
  }
}
