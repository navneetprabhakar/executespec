package com.navneet.executespec.billing.service;

import java.time.Instant;
import java.util.List;

import com.navneet.executespec.auth.service.TierEnforcementService;
import com.navneet.executespec.billing.entity.BillingPlan;
import com.navneet.executespec.billing.entity.BillingSubscription;
import com.navneet.executespec.billing.repository.BillingPlanRepository;
import com.navneet.executespec.billing.repository.BillingSubscriptionRepository;

/** Common transaction lock order and remaining-source rule for webhook and period-end writers. */
public final class EntitlementTransitionPolicy {
  private EntitlementTransitionPolicy() {}

  public static boolean tryAcquire(BillingSubscriptionRepository repo, BillingSubscription sub) {
    return tryAcquire(repo, sub.getUserId(), sub.getOrgId());
  }

  static boolean tryAcquire(BillingSubscriptionRepository repo, String user, String org) {
    return repo.tryEntitlementLock("user:" + user)
        && (org == null || repo.tryEntitlementLock("org:" + org));
  }

  static void requireCheckout(
      BillingSubscription sub, String type, String entity, String plan, String customer) {
    String expected =
        switch (type) {
          case "ORG" -> sub.getOrgId();
          case "USER" -> sub.getUserId();
          default -> null;
        };
    if (entity.isBlank()
        || !entity.equals(expected)
        || customer.isBlank()
        || (sub.getBillingEntityType() != null && !type.equals(sub.getBillingEntityType()))
        || (sub.getBillingEntityId() != null && !entity.equals(sub.getBillingEntityId()))
        || sub.getBillingPlanId() == null
        || !sub.getBillingPlanId().toString().equals(plan)
        || (sub.getGatewayCustomerId() != null
            && !sub.getGatewayCustomerId().isBlank()
            && !customer.equals(sub.getGatewayCustomerId()))) {
      throw new IllegalStateException("Stripe checkout does not match pending subscription");
    }
  }

  /** Resolve user and organization independently. Unreadable or conflicting sources need review. */
  public static Projection projection(
      BillingPlanRepository plans, List<BillingSubscription> sources, BillingPlan activating) {
    Instant now = Instant.now();
    var best = activating == null ? Projection.FREE : Projection.from(activating);
    boolean ambiguous = false;
    for (var sub : sources) {
      if (sub.getCurrentPeriodEnd() != null && !sub.getCurrentPeriodEnd().isAfter(now)) continue;
      if (sub.getBillingPlanId() == null) return Projection.HOLD;
      var plan = plans.findById(sub.getBillingPlanId()).orElse(null);
      if (plan == null || plan.getTier() == null || plan.getTier().isBlank())
        return Projection.HOLD;
      var choice = Projection.from(plan);
      int rank = TierEnforcementService.tierRank(choice.tier());
      int prior = TierEnforcementService.tierRank(best.tier());
      if (rank > prior) {
        best = choice;
        ambiguous = false;
      } else if (rank == prior && !choice.equals(best)) ambiguous = true;
    }
    return ambiguous ? Projection.HOLD : best;
  }

  public record Projection(String tier, String mode) {
    private static final Projection FREE = new Projection("FREE", "SYSTEM");
    private static final Projection HOLD = new Projection(null, null);

    private static Projection from(BillingPlan plan) {
      String tier = BillingTierBridgeService.authTierFor(plan.getTier());
      if ("FREE".equals(tier)) return FREE;
      String mode =
          plan.getKeyMode() == null
              ? null
              : BillingTierBridgeService.keySourceModeFor(plan.getKeyMode());
      return new Projection(tier, mode);
    }

    public boolean free() {
      return "FREE".equals(tier);
    }

    public void applyUser(
        com.navneet.executespec.auth.repository.AppUserRepository users, String id) {
      if (tier == null)
        throw new com.navneet.executespec.billing.exception.UnresolvedWebhookDependencyException(
            "Paid sources require review");
      users
          .findById(id)
          .ifPresent(
              user -> {
                if (!tier.equals(user.getTier())) {
                  user.setTier(tier);
                  users.save(user);
                }
              });
    }

    public void applyOrg(com.navneet.executespec.auth.repository.OrgRepository orgs, String id) {
      if (tier == null)
        throw new com.navneet.executespec.billing.exception.UnresolvedWebhookDependencyException(
            "Organization sources require review");
      if (mode == null) return;
      orgs.findById(id)
          .ifPresent(
              org -> {
                if (!tier.equals(org.getTier()) || !mode.equals(org.getKeySourceMode())) {
                  org.setTier(tier);
                  org.setKeySourceMode(mode);
                  orgs.save(org);
                }
              });
    }
  }
}
