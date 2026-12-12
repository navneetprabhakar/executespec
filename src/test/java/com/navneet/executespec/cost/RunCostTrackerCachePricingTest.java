package com.navneet.executespec.cost;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.util.Optional;

import com.navneet.executespec.pricing.ModelPricing;
import com.navneet.executespec.pricing.ModelPricingRepository;
import com.navneet.executespec.router.ModelResolver;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 2026-05-06 — pins the cache-pricing single-source-of-truth refactor.
 *
 * <p>Before: {@code RunCostTracker.priceCall} had hardcoded per-provider cache-read multipliers
 * (Anthropic 0.10, OpenAI 0.50, Gemini 0.25) that ignored the YAML {@code cached-input-per-1m}
 * field entirely. After: YAML's {@code cached-input-per-1m} is the only knob.
 *
 * <p>Tests use reflection to call the private {@code priceCall} directly so we can pin the math
 * without spinning up the full Spring context.
 */
class RunCostTrackerCachePricingTest {

  private ModelPricingRepository pricingRepo;
  private RunCostTracker tracker;
  private Method priceCall;

  @BeforeEach
  void setUp() throws Exception {
    pricingRepo = mock(ModelPricingRepository.class);
    ModelResolver resolver = mock(ModelResolver.class);
    tracker = new RunCostTracker(pricingRepo, resolver);
    priceCall =
        RunCostTracker.class.getDeclaredMethod(
            "priceCall",
            String.class,
            String.class,
            long.class,
            long.class,
            long.class,
            long.class);
    priceCall.setAccessible(true);
  }

  private double price(
      String provider, String model, long inTok, long outTok, long cacheWrite, long cacheRead)
      throws Exception {
    return (double)
        priceCall.invoke(tracker, provider, model, inTok, outTok, cacheWrite, cacheRead);
  }

  private void seedPricing(
      String provider, String model, double inRate, double cachedRate, double outRate) {
    ModelPricing p = new ModelPricing();
    p.setInputCostPer1m(inRate);
    p.setCachedInputCostPer1m(cachedRate);
    p.setOutputCostPer1m(outRate);
    lenient()
        .when(pricingRepo.findByIdProviderAndIdModel(provider, model))
        .thenReturn(Optional.of(p));
  }

  // Anthropic — input is uncached-only, cache write billed at 1.25× input

  @Test
  void anthropic_noCacheActivity_costMatchesYaml() throws Exception {
    seedPricing("anthropic", "claude-sonnet-4-6", 3.00, 0.30, 15.00);
    // 1M in / 1M out → $3 input + $15 output = $18
    double cost = price("anthropic", "claude-sonnet-4-6", 1_000_000, 1_000_000, 0, 0);
    assertThat(cost).isEqualTo(18.0, within(0.001));
  }

  @Test
  void anthropic_cacheRead_billedAtYamlCachedRate() throws Exception {
    seedPricing("anthropic", "claude-sonnet-4-6", 3.00, 0.30, 15.00);
    // Anthropic: input_tokens IS uncached-only. So 1M cacheRead is billed at $0.30, not
    // overlapping with input_tokens.
    // 1M in (uncached) × $3 + 1M cacheRead × $0.30 + 0 out = $3 + $0.30 = $3.30
    double cost = price("anthropic", "claude-sonnet-4-6", 1_000_000, 0, 0, 1_000_000);
    assertThat(cost).isEqualTo(3.30, within(0.001));
  }

  @Test
  void anthropic_cacheWrite_billedAt125xInput() throws Exception {
    seedPricing("anthropic", "claude-sonnet-4-6", 3.00, 0.30, 15.00);
    // 1M cacheWrite × $3 × 1.25 = $3.75
    double cost = price("anthropic", "claude-sonnet-4-6", 0, 0, 1_000_000, 0);
    assertThat(cost).isEqualTo(3.75, within(0.001));
  }

  // OpenAI — prompt_tokens INCLUDES cached_tokens, so subtract. Cache rate is now $1.25.

  @Test
  void openai_cacheRead_billedAtYaml1_25_perM() throws Exception {
    // YAML post-2026-05-06: cached-input-per-1m = $1.25 (50% of $2.50 input).
    seedPricing("openai", "gpt-5.4", 2.50, 1.25, 15.00);
    // 1M prompt_tokens (includes 500K cached). Uncached portion = 500K × $2.50 = $1.25.
    // Cache portion = 500K × $1.25 = $0.625.
    // Total = $1.875.
    double cost = price("openai", "gpt-5.4", 1_000_000, 0, 0, 500_000);
    assertThat(cost).isEqualTo(1.875, within(0.001));
  }

  @Test
  void openai_noCacheActivity_subtractZero_billsAllAtInputRate() throws Exception {
    seedPricing("openai", "gpt-5.4", 2.50, 1.25, 15.00);
    // 1M in × $2.50 + 500K out × $15 = $2.50 + $7.50 = $10.00
    double cost = price("openai", "gpt-5.4", 1_000_000, 500_000, 0, 0);
    assertThat(cost).isEqualTo(10.0, within(0.001));
  }

  // Gemini — same shape as OpenAI. Cache rate = 10% of input (Google's 90% context-cache
  // discount, ai.google.dev pricing; corrected from the earlier 25% matrix convention 2026-05-21).
  // ─

  @Test
  void gemini31Pro_cacheRead_usesConservativeLongContextRate() throws Exception {
    // YAML 2026-07-24 uses Google's >200K tier until stepped pricing is representable.
    seedPricing("gemini", "gemini-3.1-pro-preview", 4.00, 0.40, 18.00);
    // 1M promptTokenCount (includes 200K cachedContentTokenCount).
    // Uncached portion = 800K × $4.00 = $3.20.
    // Cache portion = 200K × $0.40 = $0.08.
    // Total = $3.28.
    double cost = price("gemini", "gemini-3.1-pro-preview", 1_000_000, 0, 0, 200_000);
    assertThat(cost).isEqualTo(3.28, within(0.001));
  }

  @Test
  void gemini36Flash_cacheRate_0_15_perM() throws Exception {
    // YAML 2026-07-24: Gemini 3.6 Flash input $1.50, cached $0.15.
    seedPricing("gemini", "gemini-3.6-flash", 1.50, 0.15, 7.50);
    // 100K total in, 50K cached → 50K uncached × $1.50/M + 50K cached × $0.15/M
    // = $0.075 + $0.0075 = $0.0825
    double cost = price("gemini", "gemini-3.6-flash", 100_000, 0, 0, 50_000);
    assertThat(cost).isEqualTo(0.0825, within(0.0001));
  }

  @Test
  void openrouterChineseModel_usesLiteralOpenRouterPricingRowBeforeOwnerFallback()
      throws Exception {
    seedPricing("openrouter", "deepseek-v4-flash", 0.10, 0.02, 0.20);
    seedPricing("openai", "deepseek-v4-flash", 9.99, 9.99, 9.99);

    double cost = price("openrouter", "deepseek-v4-flash", 1_000_000, 1_000_000, 0, 0);

    assertThat(cost).isEqualTo(0.30, within(0.001));
  }

  @Test
  void openrouterDirectProviderModel_fallsBackToOwnerPricingWhenLiteralRouteRowMissing()
      throws Exception {
    when(pricingRepo.findByIdProviderAndIdModel("openrouter", "gpt-5.4"))
        .thenReturn(Optional.empty());
    seedPricing("openai", "gpt-5.4", 2.50, 1.25, 15.00);

    double cost = price("openrouter", "gpt-5.4", 1_000_000, 1_000_000, 0, 0);

    assertThat(cost).isEqualTo(17.50, within(0.001));
  }

  @Test
  void deepseekNativeAlias_usesNativePricingRow() throws Exception {
    when(pricingRepo.findByIdProviderAndIdModel("deepseek", "deepseek-v4-flash"))
        .thenReturn(Optional.empty());
    seedPricing("deepseek", "deepseek-v4-flash-native", 0.27, 0.027, 1.10);

    double cost = price("deepseek", "deepseek-v4-flash", 1_000_000, 1_000_000, 0, 0);

    assertThat(cost).isEqualTo(1.37, within(0.001));
  }

  // YAML cached rate missing — defensive fallback to 10% of input

  @Test
  void cachedRateMissing_fallsBackToTenPercentOfInput() throws Exception {
    // Pretend the YAML row is from before the 2026-05-06 cache-rate seeding —
    // cachedInputCostPer1m is null. Defensive code falls back to inRate * 0.10
    // (the Anthropic-shape default) so the cost path doesn't crash with NPE.
    ModelPricing p = new ModelPricing();
    p.setInputCostPer1m(2.50);
    p.setCachedInputCostPer1m(null);
    p.setOutputCostPer1m(15.0);
    when(pricingRepo.findByIdProviderAndIdModel("anthropic", "claude-legacy"))
        .thenReturn(Optional.of(p));

    // Anthropic semantics: input_tokens is uncached-only, so 1M in × $2.50 + 1M cached × $0.25
    // (= $2.50 × 0.10 fallback) = $2.75.
    double cost = price("anthropic", "claude-legacy", 1_000_000, 0, 0, 1_000_000);
    assertThat(cost).isEqualTo(2.5 + 0.25, within(0.001));
  }

  // No pricing row at all → 0

  @Test
  void noPricingRow_returnsZero() throws Exception {
    when(pricingRepo.findByIdProviderAndIdModel("anthropic", "no-such-model"))
        .thenReturn(Optional.empty());
    assertThat(price("anthropic", "no-such-model", 1_000_000, 1_000_000, 0, 0)).isZero();
  }

  @Test
  void openRouterOwnerFallbackStillUsesCachedInclusiveWireTokens() throws Exception {
    seedPricing("anthropic", "claude-synthetic", 10.0, 1.0, 20.0);
    assertThat(price("openrouter", "claude-synthetic", 100, 20, 0, 50))
        .isEqualTo(0.00095, within(0.000000001));
  }
}
