package com.navneet.executespec.billing.service;

import java.math.BigInteger;

final class RefundShare {
  private RefundShare() {}

  static long of(long paid, long remaining, long total) {
    if (paid < 0 || total <= 0 || remaining < 0 || remaining > total)
      throw new IllegalArgumentException("Invalid refund basis");
    return BigInteger.valueOf(paid)
        .multiply(BigInteger.valueOf(remaining))
        .divide(BigInteger.valueOf(total))
        .longValueExact();
  }
}
