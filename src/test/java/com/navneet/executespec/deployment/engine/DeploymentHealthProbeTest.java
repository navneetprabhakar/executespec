package com.navneet.executespec.deployment.engine;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

class DeploymentHealthProbeTest {
  final HttpClient client = mock(HttpClient.class);
  final DeploymentHealthProbe probe = new DeploymentHealthProbe(client, ignored -> {});

  @ParameterizedTest
  @ValueSource(ints = {200, 204, 299, 301, 401, 404, 500})
  void only2xxProvesHealthAndEveryRequestHasADeadline(int status) throws Exception {
    HttpResponse<Void> response = mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(status);
    when(client.send(any(), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<Void>>any()))
        .thenReturn(response);
    assertThat(probe.healthy("https://synthetic.example.test/", "health?probe=1"))
        .isEqualTo(status >= 200 && status < 300);
    var requests = ArgumentCaptor.forClass(HttpRequest.class);
    verify(client, times(status < 300 ? 1 : 5)).send(requests.capture(), any());
    assertThat(requests.getAllValues())
        .allSatisfy(
            request -> {
              assertThat(request.timeout()).contains(Duration.ofSeconds(10));
              assertThat(request.uri().toString())
                  .isEqualTo("https://synthetic.example.test/health?probe=1");
            });
  }

  @Test
  void interruptionStopsRetriesAndPreservesCancellation() throws Exception {
    when(client.send(any(), any())).thenThrow(new InterruptedException("synthetic cancellation"));
    try {
      assertThat(probe.healthy("https://synthetic.example.test", "/health")).isFalse();
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
      verify(client).send(any(), any());
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void unavailableTransportDoesNotProveHealth() throws Exception {
    when(client.send(any(), any()))
        .thenThrow(new java.net.http.HttpTimeoutException("synthetic timeout"));
    assertThat(probe.healthy("https://synthetic.example.test", "/health")).isFalse();
    verify(client, times(5)).send(any(), any());
  }
}
