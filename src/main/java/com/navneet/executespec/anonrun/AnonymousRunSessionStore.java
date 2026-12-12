package com.navneet.executespec.anonrun;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Token-hashed anonymous sessions. One Redis script couples owner, status and expiry updates.
 * Legacy raw-token sessions remain readable and are imported without replacing a newer hashed row.
 * Binding does not activate the separately disabled real-execution workflow.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AnonymousRunSessionStore {

  private static final String KEY_PREFIX = "v3:anon-run:sess:";

  private static final String CLAIM_PREFIX = "v3:anon-run:claim:";
  private static final DefaultRedisScript<String> MUTATE = mutationScript();

  private static DefaultRedisScript<String> mutationScript() {
    var script = new DefaultRedisScript<String>();
    script.setLocation(new ClassPathResource("redis/anonymous-session-mutate.lua"));
    script.setResultType(String.class);
    return script;
  }

  public static final Duration SESSION_TTL = Duration.ofHours(24);

  private final StringRedisTemplate redis;
  private final ObjectMapper mapper;

  public void save(AnonymousRunSession session) {
    if (session == null || session.token() == null || session.token().isBlank()) {
      // The token is the only addressing key this store has. Persisting a tokenless record would
      // write an unreachable row under the digest of "", so fail loudly instead (RR-665).
      throw new IllegalArgumentException("anonymous session has no token; refusing to persist");
    }
    try {
      mutate(session.token(), "SAVE", mapper.writeValueAsString(withoutToken(session)));
    } catch (JsonProcessingException e) {
      // Should never trip — record fields are all primitives + strings.
      // Log loud + rethrow so the controller surfaces a 500 instead of
      // silently losing the session.
      log.error(
          "v3 anon-run session serialize failed session={}: {}",
          fingerprint(session.token()),
          e.getMessage());
      throw new IllegalStateException("session serialize failed", e);
    }
  }

  /** A delayed dispatcher may update a live session, but cannot resurrect an expired bearer. */
  public void updateExisting(AnonymousRunSession session) {
    if (session == null || session.token() == null || session.token().isBlank()) {
      throw new IllegalArgumentException("anonymous session has no token");
    }
    try {
      if (mutate(session.token(), "UPDATE", mapper.writeValueAsString(withoutToken(session)))
          == null) {
        log.info(
            "Anonymous session expired before status settlement session={}",
            fingerprint(session.token()));
      }
    } catch (JsonProcessingException failure) {
      throw new IllegalStateException("session serialize failed", failure);
    }
  }

  public Optional<AnonymousRunSession> find(String token) {
    if (token == null || token.isBlank()) return Optional.empty();
    String raw = redis.opsForValue().get(KEY_PREFIX + keyHash(token));
    if (raw == null) {
      // Legacy raw-token key, written before RR-665's at-rest pass. Still readable so unexpired
      // sessions survive the deploy; the next save() rewrites it under the hashed key.
      raw = redis.opsForValue().get(KEY_PREFIX + token);
    }
    if (raw == null) return Optional.empty();
    try {
      // The stored blob carries no token (see class javadoc); re-attach the caller's own.
      return Optional.of(mapper.readValue(raw, AnonymousRunSession.class).withToken(token));
    } catch (JsonProcessingException e) {
      log.warn(
          "v3 anon-run session deserialize failed session={}: {}",
          fingerprint(token),
          e.getMessage());
      return Optional.empty();
    }
  }

  /**
   * Claim the session for a freshly-signed-up user. Returns the session as the caller may see it,
   * or empty when the token is unknown / expired.
   *
   * <p>Ownership is decided by one atomic claim-if-unbound. The returned session always carries the
   * authoritative {@code boundUserId}: when the caller lost the race (or the session was already
   * bound), that is the OTHER user's id, so the caller can see it did not win. Idempotent — a
   * second bind by the same user is a no-op that reports success.
   */
  public Optional<AnonymousRunSession> bindToUser(String token, String userId) {
    if (token == null || token.isBlank() || userId == null || userId.isBlank()) {
      return Optional.empty();
    }
    // Import compatibility state only if the hashed row is absent. IMPORT is atomic and never
    // overwrites a concurrent status update or a newer owner.
    if (redis.opsForValue().get(KEY_PREFIX + keyHash(token)) == null) {
      Optional<AnonymousRunSession> legacy = find(token);
      if (legacy.isEmpty()) return Optional.empty();
      try {
        mutate(token, "IMPORT", mapper.writeValueAsString(withoutToken(legacy.get())));
      } catch (JsonProcessingException failure) {
        throw new IllegalStateException("Unable to import anonymous session", failure);
      }
    }
    String raw = mutate(token, "BIND", userId);
    if (raw == null) return Optional.empty();
    try {
      return Optional.of(mapper.readValue(raw, AnonymousRunSession.class).withToken(token));
    } catch (JsonProcessingException failure) {
      throw new IllegalStateException("Invalid atomic anonymous session result", failure);
    }
  }

  private String mutate(String token, String mode, String value) {
    String digest = keyHash(token);
    String result =
        redis.execute(
            MUTATE,
            List.of(KEY_PREFIX + digest, CLAIM_PREFIX + digest),
            mode,
            value,
            Long.toString(SESSION_TTL.toMillis()));
    if (result == null && !"BIND".equals(mode) && !"UPDATE".equals(mode)) {
      throw new IllegalStateException("Anonymous session mutation was not acknowledged");
    }
    return result;
  }

  /**
   * RR-665 — a short, non-reversible identifier for a session, safe to log. Never log the token
   * itself: it is a bearer credential and a logged credential is a leaked credential.
   */
  static String fingerprint(String token) {
    if (token == null || token.isBlank()) return "none";
    return keyHash(token).substring(0, 12);
  }

  /**
   * RR-665 — the full one-way digest used as the Redis key, so the keyspace never contains a usable
   * bearer. Full length (not the truncated log {@link #fingerprint}) because this one has to be
   * collision-free across every live session, not merely human-correlatable.
   */
  static String keyHash(String token) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException e) {
      // SHA-256 is mandated by the JCA spec; unreachable on any supported JVM.
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  /** RR-665 — the shape actually persisted: everything except the bearer. */
  private static AnonymousRunSession withoutToken(AnonymousRunSession session) {
    return session.withToken(null);
  }
}
