package com.navneet.executespec.agent;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import lombok.extern.slf4j.Slf4j;

/**
 * Streamed transport for OpenAI-wire {@code chat/completions} (OpenAI, OpenRouter, DeepSeek,
 * Fireworks).
 *
 * <p>Returns the assembled response as the SAME JSON shape a non-streaming call returns, so the
 * caller's existing parse/normalize/billing path is reused verbatim. See {@link
 * OpenAiWireStreamAssembler} for the folding rules and {@link StreamingTransportPolicy} for why
 * time-to-first-token — not the inter-chunk gap — is the deadline that separates a dead route from
 * a slow one.
 */
@Slf4j
final class OpenAiWireStreamTransport {

  private OpenAiWireStreamTransport() {}

  /**
   * Bounded read for an ERROR body, so a hostile gateway cannot exhaust heap on the failure path.
   */
  private static final int MAX_ERROR_BODY_BYTES = 64 * 1024;

  static JsonNode stream(
      RestClient client,
      String completionsPath,
      String apiKey,
      ObjectNode body,
      StreamingTransportPolicy policy,
      Duration callerCeiling,
      Runnable onAttemptStart,
      String requestedModel,
      ObjectMapper boundedMapper,
      long maxResponseBytes) {

    body.put("stream", true);
    // Without this the streamed response carries no usage at all and every call would look free.
    body.putObject("stream_options").put("include_usage", true);

    OpenAiWireStreamAssembler assembler =
        new OpenAiWireStreamAssembler(boundedMapper, maxResponseBytes);
    Duration ttft = policy.timeToFirstToken();
    Duration total = policy.totalFor(callerCeiling);
    Duration interChunk = policy.interChunk();

    CompletableFuture<Void> firstChunk = new CompletableFuture<>();
    AtomicLong lastChunkNanos = new AtomicLong(System.nanoTime());

    if (onAttemptStart != null) onAttemptStart.run();
    long startedNanos = System.nanoTime();

    // Read on a virtual thread so the TTFT deadline is precise rather than an artifact of the
    // socket read timeout: a route that accepts the request and then goes silent is caught in
    // seconds instead of burning the whole window.
    var executor = Executors.newVirtualThreadPerTaskExecutor();
    CompletableFuture<Void> pump = new CompletableFuture<>();
    AtomicReference<InputStream> activeBody = new AtomicReference<>();
    AtomicBoolean stopped = new AtomicBoolean();
    Runnable read =
        io.micrometer.context.ContextSnapshotFactory.builder()
            .build()
            .captureAll()
            .wrap(
                (Runnable)
                    () ->
                        client
                            .post()
                            .uri(completionsPath)
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("Authorization", "Bearer " + apiKey)
                            .header("Accept", "text/event-stream")
                            .body(body)
                            .exchange(
                                (clientRequest, clientResponse) -> {
                                  InputStream input = clientResponse.getBody();
                                  activeBody.set(input);
                                  if (stopped.get()) {
                                    input.close();
                                    throw new IllegalStateException(
                                        "OpenAI-wire stream cancelled before body read");
                                  }
                                  if (clientResponse.getStatusCode().isError()) {
                                    throw errorFor(clientResponse.getStatusCode(), clientResponse);
                                  }
                                  assembler.consume(
                                      input,
                                      () -> {
                                        lastChunkNanos.set(System.nanoTime());
                                        firstChunk.complete(null);
                                      });
                                  return null;
                                }));
    var task =
        executor.submit(
            () -> {
              try {
                read.run();
                pump.complete(null);
              } catch (Throwable failure) {
                pump.completeExceptionally(failure);
              }
            });

    try {
      long remaining = total.toNanos() - (System.nanoTime() - startedNanos);
      awaitFirstToken(
          firstChunk, pump, Duration.ofNanos(Math.max(1, Math.min(ttft.toNanos(), remaining))));
      awaitCompletion(pump, startedNanos, lastChunkNanos, total, interChunk);
    } catch (RuntimeException e) {
      throw rethrow(e);
    } finally {
      stopped.set(true);
      task.cancel(true);
      InputStream input = activeBody.getAndSet(null);
      if (input != null) {
        try {
          input.close();
        } catch (java.io.IOException closeFailure) {
          log.warn(
              "OpenAI-wire stream close failed errorClass={}",
              closeFailure.getClass().getSimpleName());
        }
      }
      executor.shutdownNow();
    }

    // OpenAI documents that an interrupted or cancelled stream may never deliver the final usage
    // chunk. Say so rather than letting an absent usage object read as a measured zero: the usage
    // ledger treats a terminal fact as authoritative and would otherwise under-bill silently.
    if (!assembler.sawUsage()) {
      log.warn(
          "OpenAI-wire stream completed without a usage chunk model={} — usage unavailable for this"
              + " attempt",
          requestedModel);
    }
    return assembler.toCompletionResponse(requestedModel);
  }

  private static void awaitFirstToken(
      CompletableFuture<Void> firstChunk, CompletableFuture<Void> pump, Duration ttft) {
    try {
      CompletableFuture.anyOf(firstChunk, pump).get(ttft.toNanos(), TimeUnit.NANOSECONDS);
    } catch (TimeoutException noFirstToken) {
      throw new IllegalStateException(
          "OpenAI-wire stream produced no tokens within "
              + ttft.toSeconds()
              + "s (route not responding)");
    } catch (ExecutionException failed) {
      // The request itself failed before any token — surface that, not a timeout.
      throw rethrow(failed);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("OpenAI-wire stream interrupted awaiting first token");
    }
  }

  private static void awaitCompletion(
      CompletableFuture<Void> pump,
      long startedNanos,
      AtomicLong lastChunkNanos,
      Duration total,
      Duration interChunk) {
    while (true) {
      long now = System.nanoTime();
      long totalRemaining = total.toNanos() - (now - startedNanos);
      long chunkRemaining = interChunk.toNanos() - (now - lastChunkNanos.get());
      if (!pump.isDone() && totalRemaining <= 0) {
        throw new IllegalStateException("OpenAI-wire stream exceeded its total ceiling");
      }
      if (!pump.isDone() && chunkRemaining <= 0) {
        throw new IllegalStateException("OpenAI-wire stream exceeded its inter-chunk ceiling");
      }
      try {
        pump.get(Math.max(1, Math.min(totalRemaining, chunkRemaining)), TimeUnit.NANOSECONDS);
        return;
      } catch (TimeoutException stillStreaming) {
        // Re-read the last-chunk clock: another chunk may have renewed the idle deadline.
      } catch (ExecutionException failed) {
        throw rethrow(failed);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("OpenAI-wire stream interrupted mid-stream");
      }
    }
  }

  /**
   * Unwraps async wrappers so the router sees the SAME failure surface as the non-streaming path —
   * its retry/failover classification depends on {@link RestClientResponseException} in particular.
   */
  private static RuntimeException rethrow(Throwable e) {
    Throwable cause = e;
    // Unwrap the async wrappers so the router sees the SAME failure surface as the non-streaming
    // path; its retry/failover classification keys on RestClientResponseException in particular.
    while ((cause instanceof ExecutionException
            || cause instanceof java.util.concurrent.CompletionException)
        && cause.getCause() != null) {
      cause = cause.getCause();
    }
    if (cause instanceof RestClientResponseException responseError) {
      log.error("OpenAI-wire streamed call failed http={}", responseError.getStatusCode());
      return responseError;
    }
    log.error("OpenAI-wire streamed call failed errorClass={}", cause.getClass().getSimpleName());
    if (cause instanceof RuntimeException runtime) return runtime;
    return new IllegalStateException(cause.getMessage(), cause);
  }

  private static RestClientResponseException errorFor(
      org.springframework.http.HttpStatusCode status,
      org.springframework.http.client.ClientHttpResponse response) {
    byte[] bytes;
    try (InputStream in = response.getBody()) {
      bytes = in.readNBytes(MAX_ERROR_BODY_BYTES);
    } catch (Exception unreadable) {
      bytes = new byte[0];
    }
    String statusText;
    try {
      statusText = HttpStatus.valueOf(status.value()).getReasonPhrase();
    } catch (IllegalArgumentException ignored) {
      statusText = "";
    }
    org.springframework.http.HttpHeaders headers;
    try {
      headers = response.getHeaders();
    } catch (Exception ignored) {
      headers = new org.springframework.http.HttpHeaders();
    }
    return new RestClientResponseException(
        "OpenAI-wire error " + status.value(),
        status,
        statusText,
        headers,
        bytes,
        StandardCharsets.UTF_8);
  }
}
