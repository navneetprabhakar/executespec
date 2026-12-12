package com.navneet.executespec.billing.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import java.util.UUID;

import com.navneet.executespec.auth.repository.AppUserRepository;
import com.navneet.executespec.auth.service.PaymentAuditService;
import com.navneet.executespec.billing.entity.BillingGatewayObligation;
import com.navneet.executespec.billing.repository.BillingGatewayObligationRepository;
import com.navneet.executespec.billing.repository.InvoiceRepository;

import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

public final class RefundDocumentFixture {
  private RefundDocumentFixture() {}

  public static void verify(
      ApplicationContext application, JdbcTemplate jdbc, PlatformTransactionManager transactions) {
    var actor = UUID.randomUUID().toString();
    var subscription = UUID.randomUUID();
    var invoice = UUID.randomUUID();
    String payment = "pay_" + invoice;
    var email = actor + "@example.test";
    jdbc.update(
        "insert into app_user(id,email,first_name,last_name,password_hash,status)"
            + " values(?,?,'Synthetic','Fixture','synthetic','ACTIVE')",
        actor,
        email);
    jdbc.update(
        "insert into billing_subscription(id,user_id,billing_plan_id,status) select"
            + " ?,?,id,'UPGRADED' from billing_plan limit 1",
        subscription,
        actor);
    jdbc.update(
        "insert into"
            + " invoice(id,invoice_number,financial_year,sequence_in_year,user_id,subscription_id,invoice_type,status,subtotal,total_amount,gateway_payment_id,invoice_date,seller_name,buyer_name)"
            + " values(?,'SYNTHETIC-001','2526',1,?,?,'SUBSCRIPTION','PAID',1000,1000,?,current_date,'Fixture"
            + " seller','Fixture buyer')",
        invoice,
        actor,
        subscription,
        payment);
    var commands = application.getBean(BillingGatewayObligationService.class);
    var command =
        commands.record(
            BillingGatewayObligation.builder()
                .kind("PRORATED_REFUND")
                .userId(actor)
                .subscriptionId(subscription)
                .gateway("RAZORPAY")
                .gatewayRef(payment)
                .amountMinor(500L)
                .currency("INR")
                .idempotencyKey("synthetic-" + invoice)
                .detail("Fixture")
                .refundInvoiceId(invoice)
                .refundPlanName("Synthetic")
                .refundPlanTier("PRO")
                .refundUnusedRuns(2L)
                .refundTotalRuns(4L)
                .refundDocumentState("PENDING")
                .build());
    var id = command.getId();
    var notices = mock(BillingNotificationService.class);
    var mail = mock(InvoiceEmailService.class);
    var audits = spy(application.getBean(PaymentAuditService.class));
    var recovery =
        new RefundDocumentRecovery(
            jdbc,
            transactions,
            application.getBean(BillingGatewayObligationRepository.class),
            application.getBean(InvoiceRepository.class),
            application.getBean(InvoiceService.class),
            audits,
            application.getBean(AppUserRepository.class),
            notices,
            mail);
    recovery.drain();
    assertThat(count(jdbc, invoice)).isZero();
    var owner = UUID.randomUUID();
    assertThat(commands.claimRefund(id, owner)).isTrue();
    String receipt = "rf_" + invoice;
    assertThat(commands.finishRefund(id, owner, receipt, null)).isTrue();
    doThrow(new IllegalStateException("Synthetic audit interruption"))
        .doCallRealMethod()
        .when(audits)
        .record(
            eq("USER"),
            eq(actor),
            eq("PRORATED_REFUND"),
            eq("PRO"),
            isNull(),
            eq(actor),
            eq("Fixture"),
            eq("RAZORPAY"),
            eq(receipt),
            eq(payment),
            eq("INR"),
            eq(500L),
            eq(actor),
            isNull());
    recovery.drain();
    assertThat(count(jdbc, invoice)).isZero();
    verifyNoInteractions(mail, notices);
    assertThat(
            jdbc.update(
                "update billing_gateway_obligation set refund_document_due=now() where id=? and"
                    + " status='SUCCEEDED' and refund_document_state='PENDING' and"
                    + " refund_document_attempts=1",
                id))
        .isOne();
    commands.markUnsupported(id, "stale writer");
    recovery.drain();
    recovery.drain();
    assertThat(count(jdbc, invoice)).isOne();
    assertThat(
            jdbc.queryForObject(
                "select count(*) from invoice where original_invoice_id=? and seller_name='Fixture"
                    + " seller' and buyer_name='Fixture buyer' and total_amount=500",
                Integer.class,
                invoice))
        .isOne();
    assertThat(
            jdbc.queryForObject(
                "select refund_document_state from billing_gateway_obligation where id=?",
                String.class,
                id))
        .isEqualTo("NOTICE_REQUESTED");
    assertThat(commands.claimRefund(id, UUID.randomUUID())).isFalse();
    org.mockito.Mockito.verify(notices).sendUpgradeRefund(email, "Synthetic", 2L, 4L, 500L);
    org.mockito.Mockito.verify(mail).sendInvoice(eq(email), eq("Synthetic"), any());
  }

  private static int count(JdbcTemplate jdbc, UUID invoice) {
    return jdbc.queryForObject(
        "select count(*) from invoice where original_invoice_id=?", Integer.class, invoice);
  }
}
