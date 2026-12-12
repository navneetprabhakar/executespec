package com.navneet.executespec.billing.service;

import java.util.Objects;
import java.util.UUID;

import com.navneet.executespec.auth.repository.AppUserRepository;
import com.navneet.executespec.auth.service.PaymentAuditService;
import com.navneet.executespec.billing.entity.BillingGatewayObligation;
import com.navneet.executespec.billing.entity.Invoice;
import com.navneet.executespec.billing.repository.BillingGatewayObligationRepository;
import com.navneet.executespec.billing.repository.InvoiceRepository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * A confirmed gateway refund can outlive its initiating transaction. Never repeat the money
 * movement here.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class RefundDocumentRecovery {
  private final JdbcTemplate jdbc;
  private final PlatformTransactionManager transactions;
  private final BillingGatewayObligationRepository obligations;
  private final InvoiceRepository invoices;
  private final InvoiceService documents;
  private final PaymentAuditService audit;
  private final AppUserRepository users;
  private final BillingNotificationService notices;
  private final InvoiceEmailService mail;

  @Scheduled(fixedDelayString = "PT1M", initialDelayString = "PT1M")
  public void drain() {
    var tx = new TransactionTemplate(transactions);
    tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    var due =
        jdbc.queryForList(
            "select id from billing_gateway_obligation where status='SUCCEEDED' and"
                + " refund_document_state in ('PENDING','NOTICE_PENDING') and"
                + " refund_document_due<=now() order by refund_document_due limit 20",
            UUID.class);
    for (UUID id : due) {
      try {
        tx.executeWithoutResult(ignored -> project(id));
      } catch (RuntimeException failure) {
        log.error("Refund document transaction failed for {}", id, failure);
        tx.executeWithoutResult(
            ignored ->
                jdbc.update(
                    "update billing_gateway_obligation set"
                        + " refund_document_attempts=refund_document_attempts+1,refund_document_due=now()+interval"
                        + " '5 minutes', refund_document_state=case when"
                        + " refund_document_attempts>=4 then 'REVIEW' else 'PENDING' end where id=?"
                        + " and refund_document_state='PENDING' and refund_document_due<=now()",
                    id));
        continue;
      }
      try {
        // Commit an uncertain handoff before touching either non-transactional mail API.
        // A crash leaves visible review work instead of causing duplicate customer mail.
        var delivery = tx.execute(ignored -> prepareNotice(id));
        if (delivery == null) continue;
        var o = delivery.obligation();
        notices.sendUpgradeRefund(
            delivery.email(),
            o.getRefundPlanName(),
            o.getRefundUnusedRuns(),
            o.getRefundTotalRuns(),
            o.getAmountMinor());
        mail.sendInvoice(delivery.email(), delivery.firstName(), delivery.note());
        tx.executeWithoutResult(
            ignored ->
                jdbc.update(
                    "update billing_gateway_obligation set refund_document_state='NOTICE_REQUESTED'"
                        + " where id=? and refund_document_state='NOTICE_REVIEW'",
                    id));
      } catch (RuntimeException failure) {
        log.error("Review refund notification handoff for {}", id, failure);
      }
    }
  }

  private void project(UUID id) {
    var o = lock(id, "PENDING");
    if (o == null) return;
    var invoice = invoices.findByIdForUpdate(o.getRefundInvoiceId()).orElseThrow();
    if (!"RAZORPAY".equalsIgnoreCase(o.getGateway())
        || !"INR".equals(o.getCurrency())
        || !"INR".equals(invoice.getCurrency())
        || !"SUBSCRIPTION".equals(invoice.getInvoiceType())
        || !Objects.equals(o.getOrgId(), invoice.getOrgId())
        || !Objects.equals(o.getUserId(), invoice.getUserId())
        || !Objects.equals(o.getSubscriptionId(), invoice.getSubscriptionId())
        || o.getGatewayRef() == null
        || !o.getGatewayRef().equals(invoice.getGatewayPaymentId())
        || o.getExternalRef() == null
        || o.getExternalRef().isBlank())
      throw new IllegalStateException("Refund does not match original payment");
    var note = documents.generateCreditNote(invoice.getId(), o.getAmountMinor(), o.getDetail());
    if (note.getId() == null
        || !invoice.getId().equals(note.getOriginalInvoiceId())
        || note.getTotalAmount() != o.getAmountMinor()
        || !"INR".equals(note.getCurrency()))
      throw new IllegalStateException("Credit note does not match settlement");
    audit.record(
        "USER",
        o.getUserId(),
        "PRORATED_REFUND",
        o.getRefundPlanTier(),
        null,
        o.getUserId(),
        o.getDetail(),
        o.getGateway(),
        o.getExternalRef(),
        o.getGatewayRef(),
        o.getCurrency(),
        o.getAmountMinor(),
        o.getUserId(),
        o.getOrgId());
    if (jdbc.update(
            "update billing_gateway_obligation set"
                + " refund_credit_id=?,refund_document_state='NOTICE_PENDING',refund_document_due=now()"
                + " where id=? and refund_document_state='PENDING'",
            note.getId(),
            id)
        != 1) throw new IllegalStateException("Lost refund document ownership");
  }

  private Notice prepareNotice(UUID id) {
    var o = lock(id, "NOTICE_PENDING");
    if (o == null) return null;
    var note = invoices.findById(o.getRefundCreditId()).orElseThrow();
    var user = users.findById(o.getUserId()).orElseThrow();
    jdbc.update(
        "update billing_gateway_obligation set refund_document_state='NOTICE_REVIEW' where id=?",
        id);
    if (!"ISSUED".equals(note.getStatus())
        || !o.getRefundInvoiceId().equals(note.getOriginalInvoiceId())
        || !o.getUserId().equals(note.getUserId())
        || !Objects.equals(o.getOrgId(), note.getOrgId())
        || note.getTotalAmount() != o.getAmountMinor()
        || !"INR".equals(note.getCurrency())) {
      log.error("Review changed credit note for refund {}", id);
      return null;
    }
    return new Notice(o, note, user.getEmail(), user.getFirstName());
  }

  private BillingGatewayObligation lock(UUID id, String state) {
    if (jdbc.queryForList(
            "select id from billing_gateway_obligation where id=? and status='SUCCEEDED' and"
                + " refund_document_state=? and refund_document_due<=now() for update skip locked",
            UUID.class,
            id,
            state)
        .isEmpty()) return null;
    return obligations.findById(id).orElseThrow();
  }

  private record Notice(
      BillingGatewayObligation obligation, Invoice note, String email, String firstName) {}
}
