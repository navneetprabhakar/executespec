package com.navneet.executespec.sse;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/** Decodes cross-instance envelopes without coupling Redis callbacks to subscription admission. */
@RequiredArgsConstructor
@Slf4j
final class SseRedisListener implements MessageListener {
  @FunctionalInterface
  interface RemoteDelivery {
    void accept(String runId, String json, long sequence);
  }

  private final ObjectMapper mapper;
  private final String instanceId;
  private final String channelPrefix;
  private final RemoteDelivery delivery;

  @Override
  public void onMessage(Message message, byte[] pattern) {
    try {
      String raw = new String(message.getBody());
      String channel = new String(message.getChannel());
      String runId = channel.substring(channelPrefix.length());
      var node = mapper.readTree(raw);
      if (instanceId.equals(node.path("from").asText())) return;
      long sequence = node.path("seq").asLong(0);
      String json = mapper.writeValueAsString(node.get("data"));
      delivery.accept(runId, json, sequence);
    } catch (Exception e) {
      log.debug("[SSE] Redis listener error: {}", e.getMessage());
    }
  }
}
