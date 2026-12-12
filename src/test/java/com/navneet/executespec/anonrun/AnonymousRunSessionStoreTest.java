package com.navneet.executespec.anonrun;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

/** Real Redis qualification of atomic anonymous ownership, status and expiry. */
@org.junit.jupiter.api.Tag("integration")
class AnonymousRunSessionStoreTest {

  private static final String TOKEN = "anon-bearer-token-abcdefghijklmnop";

  private static org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
      connection;
  private static org.testcontainers.containers.GenericContainer<?> container;
  private static StringRedisTemplate redis;

  @org.junit.jupiter.api.BeforeAll
  static void startRedis() {
    String host = System.getProperty("repair.redis.host");
    int port;
    if (host == null) {
      container =
          new org.testcontainers.containers.GenericContainer<>("redis:7-alpine")
              .withExposedPorts(6379);
      container.start();
      host = container.getHost();
      port = container.getMappedPort(6379);
    } else port = Integer.parseInt(System.getProperty("repair.redis.port"));
    connection =
        new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory(host, port);
    connection.afterPropertiesSet();
    connection.start();
    redis = new StringRedisTemplate(connection);
  }

  @org.junit.jupiter.api.AfterAll
  static void stopRedis() {
    clearFixture();
    if (connection != null) connection.destroy();
    if (container != null) container.stop();
  }

  private static void clearFixture() {
    if (redis != null)
      redis.delete(
          List.of(
              "v3:anon-run:sess:" + TOKEN,
              "v3:anon-run:sess:" + AnonymousRunSessionStore.keyHash(TOKEN),
              "v3:anon-run:claim:" + AnonymousRunSessionStore.keyHash(TOKEN)));
  }

  private AnonymousRunSessionStore store;

  @BeforeEach
  void setUp() {
    clearFixture();
    ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
    store = new AnonymousRunSessionStore(redis, mapper);
    store.save(session(null));
  }

  private static AnonymousRunSession session(String boundUserId) {
    return new AnonymousRunSession(
        TOKEN, "anon-run-1", "spec", "STUB_COMPLETE", "msg", Instant.now(), null, boundUserId);
  }

  @Test
  void unbound_session_binds_to_the_caller() {
    Optional<AnonymousRunSession> bound = store.bindToUser(TOKEN, "u-alice");
    assertTrue(bound.isPresent());
    assertEquals("u-alice", bound.get().boundUserId());
  }

  @Test
  void second_bind_by_the_same_user_is_idempotent() {
    store.bindToUser(TOKEN, "u-alice");
    Optional<AnonymousRunSession> again = store.bindToUser(TOKEN, "u-alice");
    assertTrue(again.isPresent());
    assertEquals("u-alice", again.get().boundUserId());
  }

  @Test
  void a_second_account_cannot_take_over_a_bound_session() {
    store.bindToUser(TOKEN, "u-alice");
    Optional<AnonymousRunSession> bob = store.bindToUser(TOKEN, "u-bob");
    assertTrue(bob.isPresent());
    assertEquals(
        "u-alice",
        bob.get().boundUserId(),
        "bob must be told alice owns it, not handed the session");
    assertEquals("u-alice", store.find(TOKEN).orElseThrow().boundUserId());
  }

  /**
   * A session bound before the claim key existed still has exactly one owner: the legacy blob seeds
   * the claim, so a later caller cannot win a fresh claim over it.
   */
  @Test
  void legacy_bound_session_without_a_claim_key_is_still_protected() {
    store.save(session("u-alice"));
    redis.delete("v3:anon-run:claim:" + AnonymousRunSessionStore.keyHash(TOKEN));

    Optional<AnonymousRunSession> bob = store.bindToUser(TOKEN, "u-bob");
    assertEquals("u-alice", bob.orElseThrow().boundUserId());
    assertEquals("u-alice", store.find(TOKEN).orElseThrow().boundUserId());
  }

  /** The original defect: concurrent claims of one unbound token could both be told they won. */
  @Test
  void concurrent_claims_produce_exactly_one_winner() throws Exception {
    int threads = 16;
    CyclicBarrier gate = new CyclicBarrier(threads);
    CountDownLatch done = new CountDownLatch(threads);
    Map<String, AtomicInteger> selfReportedWins = new ConcurrentHashMap<>();

    for (int i = 0; i < threads; i++) {
      String userId = "u-" + i;
      selfReportedWins.put(userId, new AtomicInteger());
      Thread.ofVirtual()
          .start(
              () -> {
                try {
                  gate.await(5, TimeUnit.SECONDS);
                  Optional<AnonymousRunSession> r = store.bindToUser(TOKEN, userId);
                  if (r.isPresent() && userId.equals(r.get().boundUserId())) {
                    selfReportedWins.get(userId).incrementAndGet();
                  }
                } catch (Exception e) {
                  throw new IllegalStateException(e);
                } finally {
                  done.countDown();
                }
              });
    }
    assertTrue(done.await(15, TimeUnit.SECONDS), "binds did not finish");

    List<String> winners =
        selfReportedWins.entrySet().stream()
            .filter(e -> e.getValue().get() > 0)
            .map(Map.Entry::getKey)
            .toList();
    assertEquals(1, winners.size(), "exactly one caller may be told the claim succeeded");
    assertEquals(
        winners.get(0),
        store.find(TOKEN).orElseThrow().boundUserId(),
        "the persisted owner must be the caller that was told it won");
  }

  @Test
  void unknown_or_blank_token_binds_nothing() {
    assertTrue(store.bindToUser("no-such-token", "u-alice").isEmpty());
    assertTrue(store.bindToUser("", "u-alice").isEmpty());
    assertTrue(store.bindToUser(null, "u-alice").isEmpty());
    assertTrue(store.bindToUser(TOKEN, null).isEmpty());
  }

  /** RR-665 — the log/diagnostic identifier must not be the bearer or a usable prefix of it. */
  @Test
  void fingerprint_is_stable_and_does_not_reveal_the_token() {
    String fp = AnonymousRunSessionStore.fingerprint(TOKEN);
    assertEquals(fp, AnonymousRunSessionStore.fingerprint(TOKEN));
    assertNotEquals(TOKEN, fp);
    assertFalse(TOKEN.contains(fp), "fingerprint must not be a substring of the bearer");
    assertNotEquals(fp, AnonymousRunSessionStore.fingerprint(TOKEN + "x"));
    assertEquals("none", AnonymousRunSessionStore.fingerprint(null));
  }

  /**
   * RR-665 remainder — the bearer must not be recoverable from Redis itself. Neither any KEY nor
   * any stored VALUE may contain the token: a keyspace listing, a SCAN/MONITOR trace or a snapshot
   * handed to an operator must not yield a working credential.
   */
  @Test
  void redis_contains_the_bearer_neither_as_a_key_nor_in_a_stored_value() {
    store.bindToUser(TOKEN, "u-alice");

    for (String key :
        List.of(
            "v3:anon-run:sess:" + AnonymousRunSessionStore.keyHash(TOKEN),
            "v3:anon-run:claim:" + AnonymousRunSessionStore.keyHash(TOKEN))) {
      assertFalse(key.contains(TOKEN));
      String value = redis.opsForValue().get(key);
      org.junit.jupiter.api.Assertions.assertNotNull(value);
      assertFalse(value.contains(TOKEN));
    }
    // ...and the store is still fully usable through the caller's own token.
    AnonymousRunSession found = store.find(TOKEN).orElseThrow();
    assertEquals(TOKEN, found.token(), "the caller's token is re-attached on read");
    assertEquals("u-alice", found.boundUserId());
    assertEquals("anon-run-1", found.runId());
  }

  /** A session written under the pre-RR-665 raw-token key must stay readable across the deploy. */
  @Test
  void legacy_raw_token_key_is_still_readable_and_is_rewritten_hashed() throws Exception {
    clearFixture();
    ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
    redis
        .opsForValue()
        .set(
            "v3:anon-run:sess:" + TOKEN,
            mapper.writeValueAsString(session("u-legacy"))); // legacy blob

    AnonymousRunSession found = store.find(TOKEN).orElseThrow();
    assertEquals(TOKEN, found.token());
    assertEquals("u-legacy", found.boundUserId());

    store.save(found);
    assertTrue(
        Boolean.TRUE.equals(
            redis.hasKey("v3:anon-run:sess:" + AnonymousRunSessionStore.keyHash(TOKEN))),
        "the next write must land under the hashed key");
  }

  @Test
  void staleStatusUpdateCannotEraseOwnerAndRefreshesBothExpiries() {
    var stale = store.find(TOKEN).orElseThrow();
    store.bindToUser(TOKEN, "u-alice");
    store.updateExisting(stale.withStatus("COMPLETE", "completed"));
    var found = store.find(TOKEN).orElseThrow();
    assertEquals("u-alice", found.boundUserId());
    assertEquals("COMPLETE", found.status());
    String digest = AnonymousRunSessionStore.keyHash(TOKEN);
    Long sessionExpiry =
        redis.execute(
            new org.springframework.data.redis.core.script.DefaultRedisScript<>(
                "return redis.call('PEXPIRETIME', KEYS[1])", Long.class),
            List.of("v3:anon-run:sess:" + digest));
    Long claimExpiry =
        redis.execute(
            new org.springframework.data.redis.core.script.DefaultRedisScript<>(
                "return redis.call('PEXPIRETIME', KEYS[1])", Long.class),
            List.of("v3:anon-run:claim:" + digest));
    assertEquals(sessionExpiry, claimExpiry);
  }

  @Test
  void claimAndStatusUpdateBothSurviveConcurrentCompletion() throws Exception {
    var stale = store.find(TOKEN).orElseThrow();
    try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      CyclicBarrier gate = new CyclicBarrier(2);
      var bind =
          executor.submit(
              () -> {
                gate.await();
                return store.bindToUser(TOKEN, "u-alice");
              });
      var update =
          executor.submit(
              () -> {
                gate.await();
                store.updateExisting(stale.withStatus("COMPLETE", "done"));
                return true;
              });
      assertEquals("u-alice", bind.get(10, TimeUnit.SECONDS).orElseThrow().boundUserId());
      assertTrue(update.get(10, TimeUnit.SECONDS));
    }
    var found = store.find(TOKEN).orElseThrow();
    assertEquals("u-alice", found.boundUserId());
    assertEquals("COMPLETE", found.status());
  }

  @Test
  void delayedCompletionCannotRecreateAnExpiredSession() {
    var stale = store.find(TOKEN).orElseThrow();
    clearFixture();
    store.updateExisting(stale.withStatus("COMPLETE", "late"));
    assertTrue(store.find(TOKEN).isEmpty());
  }

  @Test
  void dispatcherStatusCannotGrantOwnership() {
    store.updateExisting(store.find(TOKEN).orElseThrow().boundTo("synthetic-dispatcher"));
    org.junit.jupiter.api.Assertions.assertNull(store.find(TOKEN).orElseThrow().boundUserId());
    assertEquals("u-alice", store.bindToUser(TOKEN, "u-alice").orElseThrow().boundUserId());
  }

  /** A tokenless record has no addressable key; persisting it would create an unreachable row. */
  @Test
  void a_session_without_a_token_is_refused_rather_than_written_under_an_empty_digest() {
    AnonymousRunSession tokenless = session("u-alice").withToken(null);
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> store.save(tokenless));
  }
}
