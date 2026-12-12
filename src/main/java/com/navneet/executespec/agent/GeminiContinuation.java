package com.navneet.executespec.agent;

import java.util.Map;

import org.springframework.ai.chat.messages.AssistantMessage;

/**
 * Opaque provider continuation belongs to the original message and model, never a global call ID.
 */
final class GeminiContinuation {
  private static final String MODEL = "gemini.continuation.model";
  private static final String SIGNATURES = "gemini.continuation.signatures";

  private GeminiContinuation() {}

  static Map<String, Object> properties(String model, Map<String, String> signatures) {
    if (model == null || signatures.isEmpty()) return Map.of();
    return Map.of(MODEL, model, SIGNATURES, Map.copyOf(signatures));
  }

  static String signature(AssistantMessage message, String model, String callId) {
    var metadata = message.getMetadata();
    if (model == null || !model.equals(metadata.get(MODEL))) return null;
    if (!(metadata.get(SIGNATURES) instanceof Map<?, ?> signatures)) return null;
    return signatures.get(callId) instanceof String signature ? signature : null;
  }
}
