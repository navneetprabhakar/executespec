package com.navneet.executespec.billing.service;

import java.util.UUID;

import com.navneet.executespec.billing.gateway.PaymentGatewayRouter;
import com.navneet.executespec.billing.repository.BillingWebhookEventRepository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
public class BillingDeliveryRecovery {
  private final BillingWebhookEventRepository receipts;
  private final BillingService billing;
  private final PaymentGatewayRouter gateways;
  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;

  public BillingDeliveryRecovery(
      BillingWebhookEventRepository receipts,
      BillingService billing,
      PaymentGatewayRouter gateways,
      JdbcTemplate jdbc,
      PlatformTransactionManager transactions) {
    this.receipts = receipts;
    this.billing = billing;
    this.gateways = gateways;
    this.jdbc = jdbc;
    tx = new TransactionTemplate(transactions);
    tx.setPropagationBehavior(
        org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  @Scheduled(initialDelay = 60000, fixedDelay = 60000)
  public void retry() {
    if (gateways.isStripeEnabled()) drain("STRIPE");
    if (gateways.isRazorpayEnabled()) drain("RAZORPAY");
  }

  private void drain(String gateway) {
    var ids =
        jdbc.queryForList(
            """
            select id from billing_webhook_event where gateway=? and not processed
            and retry_after<=now() and retry_count<8 order by retry_after,id limit 20
            """,
            UUID.class,
            gateway);
    for (var id : ids) {
      try {
        tx.executeWithoutResult(
            status ->
                receipts
                    .lockDue(id)
                    .ifPresent(
                        event -> {
                          if (!gateway.equals(event.getGateway()))
                            throw new IllegalStateException("Gateway changed");
                          billing.replayReceipt(event);
                          jdbc.update(
                              "update webhook_event_log set"
                                  + " processing_status='PROCESSED',processed_at=now() where"
                                  + " gateway=? and event_id=? and event_type=?",
                              gateway,
                              event.getEventId(),
                              event.getEventType());
                        }));
      } catch (RuntimeException failure) {
        log.warn(
            "Billing delivery {} remains outstanding ({})", id, failure.getClass().getSimpleName());
        tx.executeWithoutResult(
            status ->
                jdbc.update(
                    """
                    update billing_webhook_event set retry_count=retry_count+1,
                    retry_after=now()+interval '1 minute'*power(2,retry_count),
                    error_message='Automatic settlement did not commit'
                    where id=? and not processed and retry_after<=now() and retry_count<8
                    """,
                    id));
      }
    }
  }
}
