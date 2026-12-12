package com.navneet.executespec.billing.service;

import static org.assertj.core.api.Assertions.*;

import java.util.*;

import com.navneet.executespec.billing.entity.Invoice;

import org.junit.jupiter.api.Test;

class CreditAllocationTest {
  @Test
  void prorationCannotOverflowOrExceedOriginal() {
    assertThat(RefundShare.of(Long.MAX_VALUE, 3, 3)).isEqualTo(Long.MAX_VALUE);
    assertThat(RefundShare.of(100, 0, 3)).isZero();
    assertThatThrownBy(() -> RefundShare.of(100, 4, 3))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void splittingIntoSinglePaiseCreditsReversesEveryComponentExactly() {
    var original =
        Invoice.builder()
            .id(UUID.randomUUID())
            .subtotal(100)
            .cgstAmount(9)
            .sgstAmount(9)
            .totalTax(18)
            .totalAmount(118)
            .build();
    List<Invoice> notes = new ArrayList<>();
    for (int i = 0; i < 118; i++) {
      var part = CreditAllocation.from(original, notes, 1);
      notes.add(
          Invoice.builder()
              .invoiceType("CREDIT_NOTE")
              .status(i == 0 ? "VOID" : "ISSUED")
              .originalInvoiceId(original.getId())
              .subtotal(part.subtotal())
              .cgstAmount(part.cgst())
              .sgstAmount(part.sgst())
              .totalTax(part.cgst() + part.sgst())
              .totalAmount(1)
              .build());
    }
    assertThat(notes.stream().mapToLong(Invoice::getSubtotal).sum()).isEqualTo(100);
    assertThat(notes.stream().mapToLong(Invoice::getCgstAmount).sum()).isEqualTo(9);
    assertThat(notes.stream().mapToLong(Invoice::getSgstAmount).sum()).isEqualTo(9);
    assertThatThrownBy(() -> CreditAllocation.from(original, notes, 1))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void refusesMismatchedHistoryAndHandlesLargeAmounts() {
    var original =
        Invoice.builder()
            .id(UUID.randomUUID())
            .subtotal(Long.MAX_VALUE - 1)
            .igstAmount(1)
            .totalTax(1)
            .totalAmount(Long.MAX_VALUE)
            .build();
    assertThat(CreditAllocation.from(original, List.of(), Long.MAX_VALUE).igst()).isOne();
    var other =
        Invoice.builder()
            .currency("USD")
            .invoiceType("CREDIT_NOTE")
            .originalInvoiceId(original.getId())
            .build();
    assertThatThrownBy(() -> CreditAllocation.from(original, List.of(other), 1))
        .isInstanceOf(IllegalStateException.class);
    original.setTotalTax(0);
    assertThatThrownBy(() -> CreditAllocation.from(original, List.of(), 1))
        .isInstanceOf(IllegalStateException.class);
  }
}
