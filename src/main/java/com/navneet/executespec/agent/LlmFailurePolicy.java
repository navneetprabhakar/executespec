package com.navneet.executespec.agent;

import com.navneet.executespec.cost.ProjectedCallBudgetExceededException;
import com.navneet.executespec.executioncontext.LlmDispatchPolicyException;
import com.navneet.executespec.executioncontext.LlmExecutionContextException;
import com.navneet.executespec.executioncontext.LlmExecutionOperationException;

/** Shared distinction between terminal control failures and retryable provider failures. */
public final class LlmFailurePolicy {
  private LlmFailurePolicy() {}

  public static boolean isTerminalControlFailure(Throwable failure) {
    if (Thread.currentThread().isInterrupted() || ProviderStartFenceException.causedBy(failure))
      return true;
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof java.util.concurrent.CancellationException
          || cause instanceof InterruptedException
          || (cause instanceof java.io.InterruptedIOException
              && !(cause instanceof java.net.SocketTimeoutException))
          || cause instanceof java.nio.channels.ClosedByInterruptException
          || cause instanceof LlmDispatchPolicyException
          || cause instanceof LlmExecutionContextException
          || cause instanceof LlmExecutionOperationException
          || cause instanceof ProjectedCallBudgetExceededException
          || cause instanceof ByokContextUnavailableException) return true;
    }
    return false;
  }

  static boolean isTransientProviderFailure(Throwable failure) {
    if (isTerminalControlFailure(failure)) return false;
    // Status is authoritative even when an outer transport exception looks retryable.
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof org.springframework.web.client.RestClientResponseException response) {
        return response.getStatusCode().value() == 429
            || response.getStatusCode().is5xxServerError();
      }
      if (cause instanceof org.springframework.ai.retry.NonTransientAiException) return false;
    }
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof org.springframework.ai.retry.TransientAiException
          || cause instanceof org.springframework.web.client.ResourceAccessException
          || cause instanceof java.net.SocketTimeoutException) return true;
    }
    return false;
  }
}
