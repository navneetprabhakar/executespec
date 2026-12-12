package com.navneet.executespec.sse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

class SseEmitterAuthorizationTest {
  @Test
  void revokedReplayIsDiscardedAndLaneClosed() throws Exception {
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      SseEmitter emitter = mock(SseEmitter.class);
      CountDownLatch closed = new CountDownLatch(1);
      var delivery =
          new SseEmitterDelivery(
              "run",
              emitter,
              pool,
              () -> {},
              () -> {},
              () -> {},
              closed::countDown,
              System::nanoTime,
              () -> {
                throw new IllegalStateException("authority denied");
              });
      delivery.start();
      delivery.finishBootstrap(
          true, List.of(new SseEmitterDelivery.ReplayFrame("private replay", 1)));
      assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue();
      verify(emitter, never()).send(any(SseEmitter.SseEventBuilder.class));
      assertThat(delivery.offer("late", 2)).isFalse();
    }
  }

  @Test
  void idleHeartbeatRevalidatesAndRetiresRevokedSubscriber() throws Exception {
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      SseEmitter emitter = mock(SseEmitter.class);
      CountDownLatch sent = new CountDownLatch(1), closed = new CountDownLatch(1);
      AtomicBoolean allowed = new AtomicBoolean(true);
      AtomicLong clock = new AtomicLong(1);
      doAnswer(
              call -> {
                sent.countDown();
                return null;
              })
          .when(emitter)
          .send(any(SseEmitter.SseEventBuilder.class));
      var delivery =
          new SseEmitterDelivery(
              "run",
              emitter,
              pool,
              () -> {},
              () -> {},
              () -> {},
              closed::countDown,
              clock::get,
              () -> {
                if (!allowed.get()) throw new IllegalStateException("revoked");
              });
      delivery.start();
      delivery.finishBootstrap(true, List.of());
      assertThat(sent.await(2, TimeUnit.SECONDS)).isTrue();
      allowed.set(false);
      delivery.maintain(clock.get() + 100, 10, 1000);
      assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue();
      verify(emitter).send(any(SseEmitter.SseEventBuilder.class));
    }
  }

  @Test
  void accessRevokedAfterConnectionCommentBlocksReplayAndLiveData() throws Exception {
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      SseEmitter emitter = mock(SseEmitter.class);
      CountDownLatch closed = new CountDownLatch(1);
      var checks = new java.util.concurrent.atomic.AtomicInteger();
      var delivery =
          new SseEmitterDelivery(
              "run",
              emitter,
              pool,
              () -> {},
              () -> {},
              () -> {},
              closed::countDown,
              System::nanoTime,
              () -> {
                if (checks.incrementAndGet() > 1) throw new IllegalStateException("revoked");
              });
      delivery.start();
      delivery.offer("queued private live data", 2);
      delivery.finishBootstrap(
          true, List.of(new SseEmitterDelivery.ReplayFrame("private replay", 1)));
      assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue();
      verify(emitter).send(any(SseEmitter.SseEventBuilder.class));
      assertThat(checks.get()).isEqualTo(2);
    }
  }
}
