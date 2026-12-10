package com.navneet.executespec.agent;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;

class LlmRouterCancellationClassificationTest {

  @Test
  void wrappedInterruptIsNotRetriedAsTransientNetworkFailure() {
    RuntimeException cancelled =
        new ResourceAccessException("I/O error", new java.io.InterruptedIOException("cancelled"));

    assertThat(LlmRouter.isTransientError(cancelled)).isFalse();
  }

  @Test
  void ordinaryResourceFailureRemainsRetryable() {
    assertThat(LlmRouter.isTransientError(new ResourceAccessException("connection reset")))
        .isTrue();
  }

  @Test
  void socketTimeoutRemainsRetryable() {
    assertThat(
            LlmRouter.isTransientError(
                new ResourceAccessException(
                    "I/O error", new java.net.SocketTimeoutException("read timed out"))))
        .isTrue();
  }

  @Test
  void wrappedCancellationWinsOverNetworkFailure() {
    assertThat(
            LlmRouter.isTransientError(
                new RuntimeException(
                    "503", new java.util.concurrent.CancellationException("cancelled"))))
        .isFalse();
  }

  @Test
  void genericHttpStatusIsAuthoritative() {
    for (int status : new int[] {400, 401, 403, 404, 429, 500, 502, 503, 504}) {
      var error =
          new org.springframework.web.client.RestClientResponseException(
              "503 misleading message", status, "status", null, null, null);
      assertThat(LlmRouter.isTransientError(error))
          .as("HTTP %s", status)
          .isEqualTo(status == 429 || status >= 500);
    }
  }

  @Test
  void arbitraryMessageDoesNotAuthorizeRetry() {
    assertThat(LlmRouter.isTransientError(new IllegalArgumentException("invalid input 503")))
        .isFalse();
  }

  @Test
  void permanentStatusWinsOverOuterTransportWrapper() {
    var permanent =
        new org.springframework.web.client.RestClientResponseException(
            "permanent", 401, "unauthorized", null, null, null);
    assertThat(
            LlmRouter.isTransientError(
                new ResourceAccessException("network", new java.io.IOException(permanent))))
        .isFalse();
  }

  @Test
  void typedSpringAiFailuresRetainTheirClassification() {
    assertThat(
            LlmRouter.isTransientError(
                new org.springframework.ai.retry.TransientAiException("unavailable")))
        .isTrue();
    assertThat(
            LlmRouter.isTransientError(
                new org.springframework.ai.retry.NonTransientAiException("503")))
        .isFalse();
  }

  @Test
  void interruptFlagRemainsSetAndPreventsRetry() {
    Thread.currentThread().interrupt();
    try {
      assertThat(LlmRouter.isTransientError(new ResourceAccessException("network"))).isFalse();
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }
}
