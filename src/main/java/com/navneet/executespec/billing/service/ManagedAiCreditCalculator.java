package com.navneet.executespec.billing.service;

import org.springframework.stereotype.Service;

@Service
public class ManagedAiCreditCalculator {

  public long creditsFor(double rawCostUsd, double retailMultiplier, double creditsPerUsd) {
    if (!Double.isFinite(rawCostUsd)
        || rawCostUsd < 0
        || !Double.isFinite(retailMultiplier)
        || retailMultiplier < 0
        || !Double.isFinite(creditsPerUsd))
      throw new IllegalArgumentException("Invalid managed credit input");
    if (rawCostUsd == 0) return 0;
    double effectiveCreditsPerUsd = creditsPerUsd > 0 ? creditsPerUsd : 80.0;
    double amount = Math.ceil(rawCostUsd * retailMultiplier * effectiveCreditsPerUsd);
    if (amount >= 0x1p63) throw new ArithmeticException("Managed credits overflow");
    return (long) amount;
  }
}
