package com.navneet.executespec.billing.service;

import java.util.UUID;

import com.navneet.executespec.billing.entity.RunTopup;
import com.navneet.executespec.billing.repository.RunTopupRepository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@RequiredArgsConstructor
@Slf4j
public class TopupInvoiceQueue {
  private final JdbcTemplate jdbc;
  private final PlatformTransactionManager transactions;
  private final RunTopupRepository topups;
  private final InvoiceService invoices;

  @Transactional(propagation = Propagation.MANDATORY)
  public void enqueue(RunTopup topup, String payment, String gateway, long amount) {
    // Never book USD as INR. Preserve the obligation until the currency-aware journal is ready.
    boolean stripe = "STRIPE".equals(gateway);
    jdbc.update(
        "insert into topup_invoice_work(topup_id,gateway,payment_id,amount_minor,currency,state)"
            + " values (?,?,?,?,?,?)",
        topup.getId(),
        gateway,
        payment,
        amount,
        stripe ? "USD" : "INR",
        stripe ? "REVIEW" : "PENDING");
  }

  @Scheduled(fixedDelayString = "${billing.invoice.poll-ms:30000}")
  public void drain() {
    var tx = new TransactionTemplate(transactions);
    tx.setPropagationBehavior(
        org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    for (var id :
        jdbc.queryForList(
            "select topup_id from topup_invoice_work where state='PENDING' and retry_at<=now()"
                + " order by retry_at limit 20",
            UUID.class)) {
      try {
        tx.executeWithoutResult(status -> issue(id));
      } catch (RuntimeException failure) {
        log.error("Top-up invoice remains outstanding for {}", id, failure);
        jdbc.update(
            "update topup_invoice_work set attempts=attempts+1, retry_at=now()+interval '5"
                + " minutes', state=case when attempts>=4 then 'REVIEW' else 'PENDING' end where"
                + " topup_id=? and state='PENDING' and retry_at<=now()",
            id);
      }
    }
  }

  private void issue(UUID id) {
    var due =
        jdbc.query(
            "select payment_id, amount_minor from topup_invoice_work where topup_id=? and"
                + " currency='INR' and state='PENDING' and retry_at<=now() for update skip locked",
            (rs, n) -> new Charge(rs.getString(1), rs.getLong(2)),
            id);
    if (due.isEmpty()) return;
    var charge = due.getFirst();
    var topup = topups.findById(id).orElseThrow();
    if (!charge.payment().equals(topup.getGatewayPaymentId())
        || topup.getAmountPaidInr() != charge.amount()) {
      throw new IllegalStateException("Top-up settlement changed");
    }
    var invoice = invoices.generateTopupInvoice(topup, null, charge.payment());
    if (invoice.getTotalAmount() != charge.amount() || !"INR".equals(invoice.getCurrency())) {
      throw new IllegalStateException("Invoice total differs from settlement");
    }
    jdbc.update(
        "update topup_invoice_work set state='ISSUED',invoice_id=? where topup_id=?",
        invoice.getId(),
        id);
  }

  private record Charge(String payment, long amount) {}
}
