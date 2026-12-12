package com.navneet.executespec.billing.gateway;

import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.navneet.executespec.billing.client.RazorpayRestClient;
import com.navneet.executespec.billing.config.RazorpayConfig;
import com.navneet.executespec.billing.dto.SubscriptionInitResult;
import com.navneet.executespec.billing.dto.TopupOrderInitResult;
import com.navneet.executespec.billing.dto.VerifyPaymentRequest;
import com.navneet.executespec.billing.entity.BillingPlan;
import com.navneet.executespec.billing.exception.RazorpayApiException;
import com.navneet.executespec.billing.repository.BillingSubscriptionRepository;
import com.navneet.executespec.billing.security.WebhookSignatureVerifier;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Component
@RequiredArgsConstructor
@Slf4j
public class RazorpayGateway implements BillingGateway {

  private final RazorpayRestClient client;
  private final RazorpayConfig config;
  private final WebhookSignatureVerifier verifier;
  private final BillingSubscriptionRepository subscriptionRepo;

  @Override
  public SubscriptionInitResult createSubscription(
      String userId, String userName, String userEmail, String orgId, BillingPlan plan, int seats) {
    // 1. Get or create Razorpay customer
    String customerId = getOrCreateCustomer(userId, userName, userEmail);

    // 2. Compute max total_count. RR-418: the exact-match on "ANNUAL" silently treated
    //    every migration-seeded 'YEARLY' plan as monthly; go through the canonical alias.
    int totalCount =
        com.navneet.executespec.billing.service.BillingPeriodService.isAnnual(plan.getPeriod())
            ? 50
            : 600;

    // 3. Create Razorpay subscription. quantity = seats so per-seat (TEAM) plans
    //    charge seats × the per-seat price; flat plans (Pro/Solo) pass seats=1.
    JsonNode sub =
        client.createSubscription(
            plan.getRazorpayPlanId(),
            customerId,
            totalCount,
            seats,
            Map.of(
                "user_id", userId,
                "plan_tier", plan.getTier(),
                "key_mode", plan.getKeyMode()));

    String subId = sub.get("id").asText();
    String shortUrl = sub.has("short_url") ? sub.get("short_url").asText() : null;

    log.info(
        "Razorpay subscription created: subId={}, customerId={}, plan={}",
        subId,
        customerId,
        plan.getName());

    return new SubscriptionInitResult(subId, customerId, shortUrl, config.getKeyId());
  }

  @Override
  public boolean verifyPayment(VerifyPaymentRequest request) {
    return verifier.verifyPaymentSignature(
        request.razorpaySubscriptionId(), request.razorpayPaymentId(), request.razorpaySignature());
  }

  @Override
  public void cancelAtPeriodEnd(String gatewaySubscriptionId) {
    client.cancelSubscription(gatewaySubscriptionId, true);
    log.info("Razorpay subscription cancelled at period end: {}", gatewaySubscriptionId);
  }

  /** Cancel immediately (for upgrades — no period grace). */
  public void cancelImmediately(String gatewaySubscriptionId) {
    client.cancelSubscription(gatewaySubscriptionId, false);
    log.info("Razorpay subscription cancelled immediately: {}", gatewaySubscriptionId);
  }

  /** Issue a partial refund against a payment. Returns the Razorpay refund ID. */
  public String refundPartial(String paymentId, long amountPaise, String reason) {
    return refundPartial(paymentId, amountPaise, reason, null);
  }

  /**
   * Issue a partial refund, optionally carrying a caller-supplied gateway idempotency key so a
   * retry cannot move the customer's money twice. Returns the Razorpay refund ID.
   */
  public String refundPartial(
      String paymentId, long amountPaise, String reason, String idempotencyKey) {
    var notes =
        idempotencyKey == null
            ? java.util.Map.of("reason", reason)
            : java.util.Map.of("reason", reason, "obligation", idempotencyKey);
    JsonNode result = client.createRefund(paymentId, amountPaise, notes, idempotencyKey);
    if (idempotencyKey != null) return confirmed(result, paymentId, amountPaise, idempotencyKey);
    String refundId = result.has("id") ? result.get("id").asText() : null;
    log.info(
        "Razorpay partial refund issued: paymentId={}, amount={} paise, refundId={}",
        paymentId,
        amountPaise,
        refundId);
    return refundId;
  }

  private static String confirmed(JsonNode refund, String payment, long amount, String key) {
    if (refund == null
        || !payment.equals(refund.path("payment_id").asText())
        || !refund.path("amount").isIntegralNumber()
        || !refund.path("amount").canConvertToLong()
        || amount != refund.path("amount").longValue()
        || !"INR".equals(refund.path("currency").asText())
        || !key.equals(refund.path("notes").path("obligation").asText())
        || !"processed".equals(refund.path("status").asText())
        || refund.path("id").asText("").isBlank())
      throw new IllegalStateException("Refund settlement unconfirmed");
    return refund.path("id").asText();
  }

  public String findExistingRefundId(String paymentId, long amountPaise, String key) {
    JsonNode refunds = client.fetchPaymentRefunds(paymentId);
    if (refunds == null || !refunds.path("items").isArray())
      throw new IllegalStateException("Refund lookup unavailable");
    for (JsonNode item : refunds.path("items")) {
      if (key.equals(item.path("notes").path("obligation").asText()))
        return confirmed(item, paymentId, amountPaise, key);
    }
    return null;
  }

  @Override
  public String fetchStatus(String gatewaySubscriptionId) {
    JsonNode sub = client.fetchSubscription(gatewaySubscriptionId);
    return sub.get("status").asText();
  }

  @Override
  public String gatewayType() {
    return "RAZORPAY";
  }

  @Override
  public TopupOrderInitResult createOrder(
      long amountPaise, String currency, String receiptId, Map<String, String> notes) {
    JsonNode order = client.createOrder(amountPaise, currency, receiptId, notes);
    String orderId = order.get("id").asText();
    log.info("Razorpay order created: orderId={}, amount={}", orderId, amountPaise);

    String customerId =
        notes != null && notes.containsKey("customer_id") ? notes.get("customer_id") : null;

    return new TopupOrderInitResult(orderId, customerId, config.getKeyId(), amountPaise);
  }

  @Override
  public boolean verifyOrderPayment(String orderId, String paymentId, String signature) {
    return verifier.verifyOrderPaymentSignature(orderId, paymentId, signature);
  }

  private String getOrCreateCustomer(String userId, String name, String email) {
    return subscriptionRepo
        .findLatestCustomerIdByUserId(userId)
        .orElseGet(
            () -> {
              try {
                JsonNode cust = client.createCustomer(name, email, "");
                String custId = cust.get("id").asText();
                log.info("Created Razorpay customer: userId={}, custId={}", userId, custId);
                return custId;
              } catch (RazorpayApiException e) {
                if (e.getMessage() != null && e.getMessage().contains("Customer already exists")) {
                  // Customer exists in Razorpay but not in our DB — fetch by email
                  JsonNode existing = client.fetchCustomersByEmail(email);
                  if (existing.has("items") && existing.get("items").size() > 0) {
                    String custId = existing.get("items").get(0).get("id").asText();
                    log.info(
                        "Found existing Razorpay customer: userId={}, custId={}", userId, custId);
                    return custId;
                  }
                }
                throw e;
              }
            });
  }
}
