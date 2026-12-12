package com.navneet.executespec.billing.service;

import java.math.BigInteger;
import java.util.List;

import com.navneet.executespec.billing.entity.Invoice;

/**
 * Allocate in minor units from the locked invoice's remaining gross balance, including voided
 * notes.
 */
record CreditAllocation(long subtotal, long cgst, long sgst, long igst) {
  static CreditAllocation from(Invoice original, List<Invoice> notes, long amount) {
    if (amount <= 0) throw new IllegalArgumentException("Positive credit required");
    var remaining = components(original);
    long total = original.getTotalAmount();
    for (var note : notes) {
      if (!original.getCurrency().equals(note.getCurrency())
          || !"CREDIT_NOTE".equals(note.getInvoiceType())
          || !original.getId().equals(note.getOriginalInvoiceId()))
        throw new IllegalStateException("Credit history does not match original invoice");
      long[] applied = components(note);
      for (int i = 0; i < remaining.length; i++) {
        remaining[i] = Math.subtractExact(remaining[i], applied[i]);
        if (remaining[i] < 0)
          throw new IllegalStateException("Historical credit component exceeds invoice");
      }
      total = Math.subtractExact(total, note.getTotalAmount());
    }
    if (amount > total)
      throw new IllegalArgumentException("Credit note exceeds remaining creditable balance");
    // Largest remainders reconcile the final paise without exceeding any outstanding component.
    var allocated = new long[4];
    var residual = new long[4];
    long missing = amount;
    for (int i = 0; i < remaining.length; i++) {
      var parts =
          BigInteger.valueOf(remaining[i])
              .multiply(BigInteger.valueOf(amount))
              .divideAndRemainder(BigInteger.valueOf(total));
      allocated[i] = parts[0].longValueExact();
      residual[i] = parts[1].longValueExact();
      missing -= allocated[i];
    }
    while (missing-- > 0) {
      int best = 0;
      for (int i = 1; i < residual.length; i++) if (residual[i] > residual[best]) best = i;
      allocated[best]++;
      residual[best] = -1;
    }
    return new CreditAllocation(allocated[0], allocated[1], allocated[2], allocated[3]);
  }

  private static long[] components(Invoice row) {
    long[] amounts = {
      row.getSubtotal(), row.getCgstAmount(), row.getSgstAmount(), row.getIgstAmount()
    };
    long tax = 0;
    for (int i = 1; i < amounts.length; i++) {
      if (amounts[i] < 0) throw new IllegalStateException("Negative tax");
      tax = Math.addExact(tax, amounts[i]);
    }
    if (amounts[0] < 0
        || tax != row.getTotalTax()
        || Math.addExact(amounts[0], tax) != row.getTotalAmount())
      throw new IllegalStateException("Invoice components require reconciliation");
    return amounts;
  }
}
