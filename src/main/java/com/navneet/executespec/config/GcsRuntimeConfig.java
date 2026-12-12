package com.navneet.executespec.config;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.annotation.PostConstruct;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.cloud.storage.*;
import com.navneet.executespec.security.GeneratedSecretScanner;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Reads non-secret runtime configuration from a GCS JSON file.
 *
 * <p>Config file location: {@code gs://<DEPLOY_BUCKET>/config/runtime-config.json}
 *
 * <p>JSON format:
 *
 * <pre>{@code
 * {
 *   "CORS_ALLOWED_ORIGINS": "https://app.executespec.ai,...",
 *   "preview.previewTtlMinutes": "10",
 *   "agent.concurrency.max-runs": "10"
 * }
 * }</pre>
 *
 * <p>Values are applied as system properties on startup and can be refreshed at runtime via {@link
 * ConfigRefreshService}.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GcsRuntimeConfig {

  private static final String CONFIG_OBJECT_KEY = "config/runtime-config.json";
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final Set<String> ALLOWED_EXACT_KEYS =
      Set.of("CORS_ALLOWED_ORIGINS", "app.cors.allowed-origins");
  private static final List<String> ALLOWED_PREFIXES =
      List.of(
          "preview.",
          "agent.concurrency.",
          "execution.continuation.",
          "management.tracing.",
          "management.otlp.");
  private static final List<String> SECRET_KEY_MARKERS =
      List.of("secret", "password", "token", "api-key", "api_key", "credential", "private-key");

  private final GeneratedSecretScanner secretScanner;

  @Value("${DEPLOY_BUCKET:}")
  private String deployBucket;

  private final Map<String, String> currentConfig = new ConcurrentHashMap<>();
  private Storage storage;

  @PostConstruct
  void init() {
    if (deployBucket == null || deployBucket.isBlank()) {
      log.info("[GcsRuntimeConfig] No DEPLOY_BUCKET configured — skipping GCS config (local dev)");
      return;
    }
    try {
      this.storage = StorageOptions.getDefaultInstance().getService();
      load();
    } catch (Exception e) {
      log.warn("[GcsRuntimeConfig] Failed to initialise GCS config: {}", e.getMessage());
    }
  }

  /**
   * Load config from GCS and apply as system properties.
   *
   * @return map of keys that changed (old value → new value)
   */
  public synchronized Map<String, String> load() {
    if (storage == null || deployBucket.isBlank()) return Map.of();
    try {
      var document = readSnapshot(BlobId.of(deployBucket, CONFIG_OBJECT_KEY));
      return publish(document.entries());
    } catch (Exception failure) {
      log.warn("[GcsRuntimeConfig] Refresh failed type={}", failure.getClass().getSimpleName());
      return Map.of();
    }
  }

  public synchronized Map<String, String> getAll() {
    return Map.copyOf(currentConfig);
  }

  public synchronized void put(String key, String value) {
    validateNonSecretEntry(key, value);
    edit(key, value);
  }

  public synchronized void remove(String key) {
    validateAllowedKey(key);
    edit(key, null);
  }

  public String getBucket() {
    return deployBucket;
  }

  private record Snapshot(Long generation, Map<String, String> entries) {}

  private Snapshot readSnapshot(BlobId id) throws java.io.IOException {
    Blob blob = storage.get(id);
    if (blob == null) return new Snapshot(null, Map.of());
    long generation = blob.getGeneration();
    byte[] bytes = blob.getContent(Blob.BlobSourceOption.generationMatch());
    Map<String, String> entries = MAPPER.readValue(bytes, new TypeReference<>() {});
    entries.forEach(this::validateNonSecretEntry);
    return new Snapshot(generation, entries);
  }

  private Map<String, String> publish(Map<String, String> next) {
    var changed = new LinkedHashMap<String, String>();
    for (String key : Set.copyOf(currentConfig.keySet())) {
      if (!next.containsKey(key)) {
        String prior = currentConfig.remove(key);
        System.getProperties().remove(key, prior);
        changed.put(key, null);
      }
    }
    next.forEach(
        (key, value) -> {
          if (!value.equals(currentConfig.put(key, value))) {
            System.setProperty(key, value);
            changed.put(key, value);
          }
        });
    return changed;
  }

  private void edit(String key, String value) {
    if (storage == null || deployBucket.isBlank()) {
      throw new IllegalStateException("GCS runtime-config storage is unavailable");
    }
    BlobId id = BlobId.of(deployBucket, CONFIG_OBJECT_KEY);
    for (int attempt = 1; ; attempt++) {
      try {
        var snapshot = readSnapshot(id);
        var next = new LinkedHashMap<>(snapshot.entries());
        if (value == null) next.remove(key);
        else next.put(key, value);
        var guard =
            snapshot.generation() == null
                ? Storage.BlobTargetOption.doesNotExist()
                : Storage.BlobTargetOption.generationMatch(snapshot.generation());
        BlobInfo info =
            BlobInfo.newBuilder(id)
                .setContentType("application/json")
                .setMetadata(Map.of("updated-at", Instant.now().toString()))
                .build();
        storage.create(
            info, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(next), guard);
        publish(next);
        return;
      } catch (Exception failure) {
        if (failure instanceof com.google.cloud.storage.StorageException conflict
            && conflict.getCode() == 412
            && attempt < 3) continue;
        throw new IllegalStateException("GCS runtime-config persistence failed", failure);
      }
    }
  }

  private void validateNonSecretEntry(String key, String value) {
    validateAllowedKey(key);
    if (value == null) throw new IllegalArgumentException("Runtime-config value is required");
    if (value.length() > 4096)
      throw new IllegalArgumentException("Runtime-config value is too large");
    if (secretScanner.scan(value).isPresent()) {
      throw new IllegalArgumentException("Secrets are not allowed in runtime config");
    }
  }

  private static void validateAllowedKey(String key) {
    if (key == null || key.isBlank())
      throw new IllegalArgumentException("Runtime-config key is required");
    String normalized = key.strip();
    String lower = normalized.toLowerCase(Locale.ROOT);
    if (SECRET_KEY_MARKERS.stream().anyMatch(lower::contains)) {
      throw new IllegalArgumentException("Secret-like keys are not allowed in runtime config");
    }
    boolean allowed =
        ALLOWED_EXACT_KEYS.contains(normalized)
            || ALLOWED_PREFIXES.stream().anyMatch(normalized::startsWith);
    if (!allowed)
      throw new IllegalArgumentException("Unsupported runtime-config key: " + normalized);
  }
}
