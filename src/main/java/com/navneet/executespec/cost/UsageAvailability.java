package com.navneet.executespec.cost;

import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.model.ChatResponse;

/** Missing usage differs from explicit measured zero, including after native normalization. */
final class UsageAvailability {
  private UsageAvailability() {}

  static boolean reported(ChatResponse response) {
    if (response == null || response.getMetadata() == null) return false;
    var usage = response.getMetadata().getUsage();
    if (usage == null
        || usage instanceof EmptyUsage
        || usage.getPromptTokens() == null
        || usage.getCompletionTokens() == null
        || usage.getPromptTokens() < 0
        || usage.getCompletionTokens() < 0) return false;
    return !(response.getMetadata().get("usage_reported") instanceof Number reported)
        || reported.intValue() == 1;
  }
}
