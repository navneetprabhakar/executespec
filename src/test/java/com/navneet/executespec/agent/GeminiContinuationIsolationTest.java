package com.navneet.executespec.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.navneet.executespec.config.featureflag.FeatureFlagService;
import com.navneet.executespec.cost.RunCostTracker;
import com.navneet.executespec.cost.RunStepUsageRecorder;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.test.util.ReflectionTestUtils;

class GeminiContinuationIsolationTest {
  private static final String MODEL = "gemini-3.6-flash";
  private final ObjectMapper mapper = new ObjectMapper();
  private final GeminiNativeToolClient client =
      new GeminiNativeToolClient(
          mapper,
          mock(FeatureFlagService.class),
          mock(RunCostTracker.class),
          mock(RunStepUsageRecorder.class));

  @Test
  void repeatedUpstreamIdsCannotOverwriteAnotherMessagesContinuation() throws Exception {
    var first = parse("synthetic-signature-a");
    var second = parse("synthetic-signature-b");
    assertThat(signature(first, MODEL)).isEqualTo("synthetic-signature-a");
    assertThat(signature(second, MODEL)).isEqualTo("synthetic-signature-b");
  }

  @Test
  void unsignedMessageNeverInheritsAnEarlierMessagesSignature() throws Exception {
    parse("synthetic-signature-a");
    assertThat(signature(parse(null), MODEL)).isEmpty();
  }

  @Test
  void opaqueContinuationIsNotForwardedToAnotherModel() throws Exception {
    assertThat(signature(parse("synthetic-signature-a"), "gemini-other-model")).isEmpty();
  }

  private AssistantMessage parse(String signature) throws Exception {
    var response = mapper.createObjectNode();
    var candidate = response.putArray("candidates").addObject();
    candidate.put("finishReason", "STOP");
    var part = candidate.putObject("content").putArray("parts").addObject();
    var call = part.putObject("functionCall");
    call.put("id", "same-upstream-id");
    call.put("name", "readFile");
    call.putObject("args").put("path", "synthetic.txt");
    if (signature != null) part.put("thoughtSignature", signature);
    ChatResponse parsed =
        ReflectionTestUtils.invokeMethod(client, "parseResponse", response, MODEL);
    assertThat(parsed).isNotNull();
    return parsed.getResult().getOutput();
  }

  private String signature(AssistantMessage message, String model) {
    var request =
        GeminiNativeToolClient.GeminiToolCallRequest.builder()
            .model(model)
            .messages(List.of(message))
            .tools(List.of())
            .maxOutputTokens(128)
            .build();
    JsonNode body = ReflectionTestUtils.invokeMethod(client, "buildRequestBody", request, null);
    assertThat(body).isNotNull();
    return body.path("contents").get(0).path("parts").get(0).path("thoughtSignature").asText("");
  }
}
