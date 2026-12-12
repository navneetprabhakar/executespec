package com.navneet.executespec.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

class OpenAiWireStreamTransportTest {
  private final ObjectMapper mapper = new ObjectMapper();

  private com.fasterxml.jackson.databind.JsonNode stream(
      InputStream body, HttpStatus status, Duration ceiling) {
    RestClient client =
        RestClient.builder()
            .requestFactory(
                (uri, method) -> {
                  var request = new MockClientHttpRequest(method, uri);
                  request.setResponse(new MockClientHttpResponse(body, status));
                  return request;
                })
            .build();
    return OpenAiWireStreamTransport.stream(
        client,
        "https://synthetic.invalid/completions",
        "synthetic-key",
        mapper.createObjectNode(),
        new StreamingTransportPolicy(),
        ceiling,
        () -> {},
        "synthetic-model",
        mapper,
        4096);
  }

  @Test
  void immediateHttpFailureRetainsStatusWithoutWaitingForFirstToken() {
    assertTimeoutPreemptively(
        Duration.ofSeconds(2),
        () ->
            assertThatThrownBy(
                    () ->
                        stream(
                            new ByteArrayInputStream(new byte[0]),
                            HttpStatus.SERVICE_UNAVAILABLE,
                            Duration.ofSeconds(30)))
                .isInstanceOfSatisfying(
                    RestClientResponseException.class,
                    error -> assertThat(error.getStatusCode().value()).isEqualTo(503)));
  }

  @Test
  void emptyCompletedTransportDoesNotWaitForFirstToken() {
    assertTimeoutPreemptively(
        Duration.ofSeconds(2),
        () ->
            assertThat(
                    stream(
                            new ByteArrayInputStream(new byte[0]),
                            HttpStatus.OK,
                            Duration.ofSeconds(30))
                        .path("choices"))
                .isEmpty());
  }

  @Test
  void callerCeilingStopsAndClosesSilentBody() throws Exception {
    BlockingBody body = new BlockingBody();
    assertTimeoutPreemptively(
        Duration.ofSeconds(2),
        () ->
            assertThatThrownBy(() -> stream(body, HttpStatus.OK, Duration.ofMillis(150)))
                .isInstanceOf(IllegalStateException.class));
    assertThat(body.closed.await(1, TimeUnit.SECONDS)).isTrue();
    assertThat(body.finished.await(1, TimeUnit.SECONDS)).isTrue();
  }

  @Test
  void callerCeilingAlsoStopsAfterFirstChunk() throws Exception {
    BlockingBody body = new BlockingBody();
    var prefix =
        new ByteArrayInputStream(
            "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n"
                .getBytes(StandardCharsets.UTF_8));
    assertTimeoutPreemptively(
        Duration.ofSeconds(2),
        () ->
            assertThatThrownBy(
                    () ->
                        stream(
                            new SequenceInputStream(prefix, body),
                            HttpStatus.OK,
                            Duration.ofMillis(150)))
                .isInstanceOf(IllegalStateException.class));
    assertThat(body.closed.await(1, TimeUnit.SECONDS)).isTrue();
    assertThat(body.finished.await(1, TimeUnit.SECONDS)).isTrue();
  }

  private static final class BlockingBody extends InputStream {
    final CountDownLatch closed = new CountDownLatch(1);
    final CountDownLatch finished = new CountDownLatch(1);

    @Override
    public int read() throws IOException {
      try {
        closed.await();
        return -1;
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IOException("synthetic interrupted body", interrupted);
      } finally {
        finished.countDown();
      }
    }

    @Override
    public void close() {
      closed.countDown();
    }
  }
}
