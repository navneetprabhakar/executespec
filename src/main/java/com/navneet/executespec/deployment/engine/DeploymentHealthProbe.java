package com.navneet.executespec.deployment.engine;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

/** Bounded HTTP availability check; only a 2xx response proves this health route is serving. */
@Component
@Slf4j
public class DeploymentHealthProbe {
  private final HttpClient client;
  private final Sleeper sleeper;

  @FunctionalInterface
  interface Sleeper {
    void sleep(Duration duration) throws InterruptedException;
  }

  public DeploymentHealthProbe() {
    this(
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build(),
        duration -> Thread.sleep(duration));
  }

  DeploymentHealthProbe(HttpClient client, Sleeper sleeper) {
    this.client = client;
    this.sleeper = sleeper;
  }

  public boolean healthy(String serviceUrl, String healthPath) {
    final URI uri;
    try {
      URI base = URI.create(serviceUrl);
      String path = healthPath == null || healthPath.isBlank() ? "/" : healthPath;
      if (!path.startsWith("/")) path = "/" + path;
      URI route = URI.create(path);
      if (route.isAbsolute() || route.getRawAuthority() != null) return false;
      uri =
          new URI(
              base.getScheme(),
              base.getUserInfo(),
              base.getHost(),
              base.getPort(),
              route.getPath(),
              route.getQuery(),
              null);
    } catch (Exception invalid) {
      log.warn("Deployment health route is invalid");
      return false;
    }
    int[] delays = {5, 10, 15, 20};
    for (int attempt = 0; attempt <= delays.length; attempt++) {
      if (Thread.currentThread().isInterrupted()) return false;
      try {
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).GET().build();
        var response = client.send(request, HttpResponse.BodyHandlers.discarding());
        if (response.statusCode() >= 200 && response.statusCode() < 300) return true;
        log.warn("Deployment health attempt {} returned {}", attempt + 1, response.statusCode());
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return false;
      } catch (Exception unavailable) {
        log.warn(
            "Deployment health attempt {} unavailable: {}", attempt + 1, unavailable.getMessage());
      }
      if (attempt < delays.length) {
        try {
          sleeper.sleep(Duration.ofSeconds(delays[attempt]));
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return false;
        }
      }
    }
    return false;
  }
}
