package com.navneet.executespec.tool.remote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.navneet.executespec.agentsession.LocalHandsState;
import com.navneet.executespec.agentsession.LocalHandsStateService;
import com.navneet.executespec.sse.RunEvent;
import com.navneet.executespec.sse.SseBroadcaster;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Pins {@link RemoteToolDispatcher}:
 *
 * <ul>
 *   <li>{@code isRemote} is false until {@code register} (inert by default — the {@code
 *       ToolRegistry} branch never fires for a server-run), and false again after {@code
 *       unregister}.
 *   <li>{@code dispatch} emits a {@code TOOL_CALL} carrying the {callId, runId, name, args} frame
 *       and returns the envelope the client supplies via {@code complete}.
 *   <li>No session ⇒ an error envelope, never a throw; stray {@code complete}s are no-ops.
 * </ul>
 *
 * <p>The blocking {@code dispatch}/{@code complete} round-trip is exercised synchronously: the
 * mocked broadcaster's {@code emit} calls {@code complete} inline (emit runs before the future
 * {@code get}), so no threads are needed. Pure Mockito; no Spring context.
 */
class RemoteToolDispatcherTest {

  private final ObjectMapper om = new ObjectMapper();
  private SseBroadcaster broadcaster;
  private LocalHandsStateService stateService;
  private RemoteToolDispatcher dispatcher;

  @BeforeEach
  void setUp() {
    broadcaster = mock(SseBroadcaster.class);
    stateService = mock(LocalHandsStateService.class);
    when(stateService.settle(any(), any(), any(), any(), any(), any(), any()))
        .thenAnswer(
            call ->
                new LocalHandsStateService.Settlement(
                    LocalHandsStateService.SettlementStatus.PERSISTED, call.getArgument(6)));
    when(stateService.pending(any())).thenReturn(java.util.List.of());
    dispatcher = new RemoteToolDispatcher(broadcaster, om, stateService, 120_000L);
  }

  @Test
  void uncertainRestartDoesNotRedispatch() {
    dispatcher.register("r1");
    when(stateService.findRestartedResult(any(), any(), any(), any()))
        .thenThrow(new IllegalStateException("unavailable"));
    assertThat(dispatcher.dispatch("r1", "t1", "shell", "{}")).contains("Reconcile");
    org.mockito.Mockito.verifyNoInteractions(broadcaster);
  }

  @Test
  void uncertainSettlementLeavesWaiterForExactRetry() throws Exception {
    dispatcher.register("r1");
    when(stateService.settle(any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(
            new LocalHandsStateService.Settlement(
                LocalHandsStateService.SettlementStatus.UNAVAILABLE, null),
            new LocalHandsStateService.Settlement(
                LocalHandsStateService.SettlementStatus.ALREADY_RECORDED, "canonical"));
    doAnswer(
            call -> {
              var id =
                  om.readTree(call.getArgument(1, RunEvent.class).payload()).get("callId").asText();
              org.assertj.core.api.Assertions.assertThatThrownBy(
                      () -> dispatcher.complete("r1", id, "{}"))
                  .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
              dispatcher.complete("r1", id, "{}");
              return null;
            })
        .when(broadcaster)
        .emit(eq("r1"), any(RunEvent.class));
    assertThat(dispatcher.dispatch("r1", "t1", "readFile", "{}")).isEqualTo("canonical");
  }

  @Test
  void isRemote_togglesWithRegistration() {
    assertThat(dispatcher.isRemote("r1")).isFalse();
    assertThat(dispatcher.toolProfile("r1")).isNull();
    dispatcher.register("r1");
    assertThat(dispatcher.isRemote("r1")).isTrue();
    assertThat(dispatcher.toolProfile("r1"))
        .isEqualTo(RemoteToolDispatcher.ToolProfile.LOCAL_HANDS);
    dispatcher.unregister("r1");
    assertThat(dispatcher.isRemote("r1")).isFalse();
    assertThat(dispatcher.toolProfile("r1")).isNull();
  }

  @Test
  void explicitTerminalBenchProfileSurvivesReconnect() {
    dispatcher.register("r1", RemoteToolDispatcher.ToolProfile.TERMINAL_BENCH);

    assertThat(dispatcher.toolProfile("r1"))
        .isEqualTo(RemoteToolDispatcher.ToolProfile.TERMINAL_BENCH);

    dispatcher.disconnect("r1");
    dispatcher.reconnect("r1");
    assertThat(dispatcher.toolProfile("r1"))
        .isEqualTo(RemoteToolDispatcher.ToolProfile.TERMINAL_BENCH);
  }

  @Test
  void dispatch_withoutSession_returnsErrorEnvelope() throws Exception {
    JsonNode n = om.readTree(dispatcher.dispatch("r1", "t1", "readFile", "{\"path\":\"x\"}"));
    assertThat(n.get("ok").asBoolean()).isFalse();
    assertThat(n.get("kind").asText()).isEqualTo("INTERNAL");
  }

  @Test
  void expiredAbsoluteDeadlineRefusesToolWithoutEmission() throws Exception {
    dispatcher.register(
        "r1",
        RemoteToolDispatcher.ToolProfile.TERMINAL_BENCH,
        System.currentTimeMillis() - 1,
        5_000L);

    JsonNode result =
        om.readTree(dispatcher.dispatch("r1", "t1", "shell", "{\"command\":\"sleep 5\"}"));

    assertThat(result.path("ok").asBoolean()).isFalse();
    assertThat(result.path("kind").asText()).isEqualTo("DEADLINE_EXCEEDED");
    verify(broadcaster, org.mockito.Mockito.never()).emit(eq("r1"), any(RunEvent.class));
  }

  @Test
  void deadlineAndShutdownReserveArePropagatedInToolFrame() throws Exception {
    long deadline = System.currentTimeMillis() + 60_000L;
    dispatcher.register("r1", RemoteToolDispatcher.ToolProfile.TERMINAL_BENCH, deadline, 7_000L);
    doAnswer(
            inv -> {
              RunEvent ev = inv.getArgument(1);
              String callId = om.readTree(ev.payload()).path("callId").asText();
              dispatcher.complete("r1", callId, "{\"ok\":true,\"content\":\"done\"}");
              return null;
            })
        .when(broadcaster)
        .emit(eq("r1"), any(RunEvent.class));

    dispatcher.dispatch("r1", "t1", "readFile", "{\"path\":\"x\"}");

    ArgumentCaptor<RunEvent> cap = ArgumentCaptor.forClass(RunEvent.class);
    verify(broadcaster).emit(eq("r1"), cap.capture());
    JsonNode frame = om.readTree(cap.getValue().payload());
    assertThat(frame.path("absoluteDeadlineEpochMs").asLong()).isEqualTo(deadline);
    assertThat(frame.path("shutdownReserveMs").asLong()).isEqualTo(7_000L);
  }

  @Test
  void dispatch_emitsToolCall_andReturnsClientResult() throws Exception {
    dispatcher.register("r1");
    // Simulate the client replying the instant the TOOL_CALL is emitted.
    doAnswer(
            inv -> {
              RunEvent ev = inv.getArgument(1);
              String callId = om.readTree(ev.payload()).get("callId").asText();
              dispatcher.complete("r1", callId, "{\"ok\":true,\"content\":\"hello\"}");
              return null;
            })
        .when(broadcaster)
        .emit(eq("r1"), any(RunEvent.class));

    JsonNode result = om.readTree(dispatcher.dispatch("r1", "t1", "readFile", "{\"path\":\"x\"}"));
    assertThat(result.get("ok").asBoolean()).isTrue();
    assertThat(result.get("content").asText()).isEqualTo("hello");

    ArgumentCaptor<RunEvent> cap = ArgumentCaptor.forClass(RunEvent.class);
    verify(broadcaster).emit(eq("r1"), cap.capture());
    assertThat(cap.getValue().type()).isEqualTo("TOOL_CALL");
    JsonNode frame = om.readTree(cap.getValue().payload());
    assertThat(frame.get("runId").asText()).isEqualTo("r1");
    assertThat(frame.get("name").asText()).isEqualTo("readFile");
    assertThat(frame.get("permissionKind").asText()).isEqualTo("read");
    assertThat(frame.get("args").get("path").asText()).isEqualTo("x");
    assertThat(frame.get("callId").asText()).isNotBlank();
    assertThat(cap.getValue().data().get("permissionKind")).isEqualTo("read");
    verify(stateService)
        .record(
            eq("r1"),
            eq(frame.get("callId").asText()),
            eq(LocalHandsState.AWAITING_CLIENT),
            eq("t1"),
            eq("readFile"),
            eq("read"),
            any());
    verify(stateService)
        .settle(
            eq("r1"),
            eq(frame.get("callId").asText()),
            eq("t1"),
            eq("readFile"),
            eq("read"),
            any(),
            eq("{\"ok\":true,\"content\":\"hello\"}"));
  }

  @Test
  void dispatch_reusesExactDurableResultAfterWorkerRestart_withoutReemittingToolCall()
      throws Exception {
    dispatcher.registerAfterWorkerRestart("r1");
    when(stateService.findRestartedResult("r1", "t1", "shell", "{\"cmd\":\"touch x\"}"))
        .thenReturn(
            java.util.Optional.of(
                new LocalHandsStateService.RestartedResult(
                    "old-call", "{\"ok\":true,\"content\":\"done\"}", Instant.now())));

    JsonNode result =
        om.readTree(dispatcher.dispatch("r1", "t1", "shell", "{\"cmd\":\"touch x\"}"));

    assertThat(result.path("content").asText()).isEqualTo("done");
    verify(broadcaster, org.mockito.Mockito.never()).emit(eq("r1"), any(RunEvent.class));
    verify(stateService).findRestartedResult("r1", "t1", "shell", "{\"cmd\":\"touch x\"}");
  }

  @Test
  void complete_onUnknownSessionOrCall_isNoop() {
    assertThatCode(() -> dispatcher.complete("nope", "c1", "{}")).doesNotThrowAnyException();
    dispatcher.register("r1");
    assertThatCode(() -> dispatcher.complete("r1", "unknown", "{}")).doesNotThrowAnyException();
  }

  @Test
  void duplicateResults_areFirstWriterWins_andPersistOneTerminalTransition() throws Exception {
    dispatcher.register("r1");
    CountDownLatch emitted = new CountDownLatch(1);
    String[] callId = new String[1];
    doAnswer(
            invocation -> {
              RunEvent event = invocation.getArgument(1);
              callId[0] = om.readTree(event.payload()).path("callId").asText();
              emitted.countDown();
              return null;
            })
        .when(broadcaster)
        .emit(eq("r1"), any(RunEvent.class));

    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<String> result =
          executor.submit(() -> dispatcher.dispatch("r1", "t1", "readFile", "{}"));
      assertThat(emitted.await(2, TimeUnit.SECONDS)).isTrue();

      dispatcher.complete("r1", callId[0], "{\"ok\":true,\"content\":\"first\"}");
      // A retried HTTP response must not append a second terminal event or replace the result.
      dispatcher.complete("r1", callId[0], "{\"ok\":true,\"content\":\"duplicate\"}");

      assertThat(om.readTree(result.get(2, TimeUnit.SECONDS)).path("content").asText())
          .isEqualTo("first");
      verify(stateService, org.mockito.Mockito.times(1))
          .settle(
              eq("r1"),
              eq(callId[0]),
              eq("t1"),
              eq("readFile"),
              eq("read"),
              any(),
              eq("{\"ok\":true,\"content\":\"first\"}"));
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void permissionKind_defaultsUnknownToolsToShellForFailClosedClients() throws Exception {
    dispatcher.register("r1");
    doAnswer(
            inv -> {
              RunEvent ev = inv.getArgument(1);
              String callId = om.readTree(ev.payload()).get("callId").asText();
              dispatcher.complete(
                  "r1", callId, "{\"ok\":false,\"kind\":\"INVALID_ARGS\",\"message\":\"unknown\"}");
              return null;
            })
        .when(broadcaster)
        .emit(eq("r1"), any(RunEvent.class));

    dispatcher.dispatch("r1", "t1", "futureDangerousTool", "{}");

    ArgumentCaptor<RunEvent> cap = ArgumentCaptor.forClass(RunEvent.class);
    verify(broadcaster).emit(eq("r1"), cap.capture());
    JsonNode frame = om.readTree(cap.getValue().payload());
    assertThat(frame.get("permissionKind").asText()).isEqualTo("shell");
    assertThat(cap.getValue().data().get("permissionKind")).isEqualTo("shell");
  }

  @Test
  void permissionKind_classifies_cliProtocolTools() throws Exception {
    assertPermissionKind("update_plan", "read");
    assertPermissionKind("todo", "read");
    assertPermissionKind("ast_edit", "edit");
    assertPermissionKind("mcp_client", "shell");
  }

  @Test
  void disconnect_keepsCallPending_andReconnectReemitsIt() throws Exception {
    dispatcher.register("r1");
    CountDownLatch firstEmission = new CountDownLatch(1);
    AtomicInteger emissionCount = new AtomicInteger();
    String[] callId = new String[1];
    doAnswer(
            inv -> {
              RunEvent event = inv.getArgument(1);
              callId[0] = om.readTree(event.payload()).get("callId").asText();
              if (emissionCount.incrementAndGet() == 1) {
                firstEmission.countDown();
              } else {
                dispatcher.complete("r1", callId[0], "{\"ok\":true,\"content\":\"resumed\"}");
              }
              return null;
            })
        .when(broadcaster)
        .emit(eq("r1"), any(RunEvent.class));

    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<String> result =
          executor.submit(() -> dispatcher.dispatch("r1", "t1", "readFile", "{}"));
      assertThat(firstEmission.await(2, TimeUnit.SECONDS)).isTrue();

      dispatcher.disconnect("r1");
      assertThat(result.isDone()).isFalse();
      dispatcher.reconnect("r1");

      assertThat(om.readTree(result.get(2, TimeUnit.SECONDS)).path("content").asText())
          .isEqualTo("resumed");
      assertThat(emissionCount).hasValue(2);
      verify(stateService)
          .record(
              eq("r1"),
              eq(callId[0]),
              eq(LocalHandsState.CLIENT_RECONNECTED),
              eq("t1"),
              eq("readFile"),
              eq("read"),
              any());
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void reconnectRenewsPendingCallDeadline() throws Exception {
    // Timings scaled up (was 120ms deadline / 80+70ms sleeps) so scheduling jitter under a loaded
    // CI runner cannot race the deadline: renewal margin is now ~800ms, not ~50ms. The renewal
    // semantics are unchanged — the total elapsed still crosses the ORIGINAL deadline, proving the
    // reconnect renewed it.
    dispatcher = new RemoteToolDispatcher(broadcaster, om, stateService, 2000L);
    dispatcher.register("r1");
    CountDownLatch firstEmission = new CountDownLatch(1);
    AtomicInteger emissions = new AtomicInteger();
    String[] callId = new String[1];
    doAnswer(
            invocation -> {
              RunEvent event = invocation.getArgument(1);
              callId[0] = om.readTree(event.payload()).path("callId").asText();
              if (emissions.incrementAndGet() == 1) firstEmission.countDown();
              return null;
            })
        .when(broadcaster)
        .emit(eq("r1"), any(RunEvent.class));

    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<String> result =
          executor.submit(() -> dispatcher.dispatch("r1", "t1", "readFile", "{}"));
      assertThat(firstEmission.await(2, TimeUnit.SECONDS)).isTrue();
      Thread.sleep(1200L);
      dispatcher.disconnect("r1");
      dispatcher.reconnect("r1");
      Thread.sleep(1200L);

      // t≈2400ms > original 2000ms deadline: without renewal the call would have timed out
      // (isDone==true); still pending here proves reconnect renewed the deadline (new expiry
      // ≈3200ms).
      assertThat(result.isDone()).isFalse();
      dispatcher.complete("r1", callId[0], "{\"ok\":true,\"content\":\"handoff\"}");
      assertThat(om.readTree(result.get(2, TimeUnit.SECONDS)).path("content").asText())
          .isEqualTo("handoff");
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void malformedClientResultFailsPendingCallWithoutWaitingForTimeout() throws Exception {
    dispatcher.register("r1");
    doAnswer(
            invocation -> {
              RunEvent event = invocation.getArgument(1);
              String callId = om.readTree(event.payload()).path("callId").asText();
              assertThat(dispatcher.rejectMalformed("r1", callId)).isTrue();
              return null;
            })
        .when(broadcaster)
        .emit(eq("r1"), any(RunEvent.class));

    JsonNode result = om.readTree(dispatcher.dispatch("r1", "t1", "readFile", "{}"));

    assertThat(result.path("kind").asText()).isEqualTo("CLIENT_PROTOCOL_ERROR");
    verify(stateService)
        .record(
            eq("r1"),
            any(),
            eq(LocalHandsState.CLIENT_PROTOCOL_ERROR),
            eq("t1"),
            eq("readFile"),
            eq("read"),
            any());
  }

  @Test
  void timeout_returnsClientStateInsteadOfInternalToolFailure() throws Exception {
    dispatcher = new RemoteToolDispatcher(broadcaster, om, stateService, 1L);
    dispatcher.register("r1");

    JsonNode result = om.readTree(dispatcher.dispatch("r1", "t1", "shell", "{}"));

    assertThat(result.path("kind").asText()).isEqualTo("CLIENT_TIMEOUT");
    verify(stateService)
        .record(
            eq("r1"),
            any(),
            eq(LocalHandsState.CLIENT_TIMEOUT),
            eq("t1"),
            eq("shell"),
            eq("shell"),
            any());
  }

  @Test
  void restartStatus_doesNotPretendDurableCallCanResumeMissingWorkerFuture() {
    LocalHandsStateService.PendingCall pending =
        new LocalHandsStateService.PendingCall(
            "call-restart",
            "r1",
            "t1",
            "readFile",
            "read",
            "{\"callId\":\"call-restart\"}",
            LocalHandsState.AWAITING_CLIENT,
            Instant.now());
    when(stateService.pending("r1")).thenReturn(List.of(pending));

    RemoteToolDispatcher restarted = new RemoteToolDispatcher(broadcaster, om, stateService, 1000L);

    RemoteToolDispatcher.ReconnectStatus status = restarted.reconnectStatus("r1");

    assertThat(status.state()).isEqualTo("RESTART_REQUIRES_NEW_RUN");
    assertThat(status.workerWaitRebound()).isFalse();
    assertThat(status.pendingCalls())
        .extracting(LocalHandsStateService.PendingCall::callId)
        .containsExactly("call-restart");
    verify(broadcaster, org.mockito.Mockito.never()).emit(eq("r1"), any(RunEvent.class));
  }

  @Test
  void restartStatus_marksPersistedCallOlderThanLeaseAsStale() {
    LocalHandsStateService.PendingCall stale =
        new LocalHandsStateService.PendingCall(
            "call-stale",
            "r1",
            "t1",
            "shell",
            "shell",
            "{\"callId\":\"call-stale\"}",
            LocalHandsState.AWAITING_CLIENT,
            Instant.now().minusSeconds(10));
    when(stateService.pending("r1")).thenReturn(List.of(stale));

    RemoteToolDispatcher restarted =
        new RemoteToolDispatcher(broadcaster, om, stateService, 1000L, 1L);

    RemoteToolDispatcher.ReconnectStatus status = restarted.reconnectStatus("r1");

    assertThat(status.state()).isEqualTo("RESTART_REQUIRES_NEW_RUN");
    assertThat(status.pendingCalls()).isEmpty();
    assertThat(status.staleCallIds()).containsExactly("call-stale");
  }

  @Test
  void pendingCalls_filtersExpiredLeaseAfterLongReconnect() {
    LocalHandsStateService.PendingCall stale =
        new LocalHandsStateService.PendingCall(
            "call-stale",
            "r1",
            "t1",
            "readFile",
            "read",
            "{\"callId\":\"call-stale\"}",
            LocalHandsState.AWAITING_CLIENT,
            Instant.now().minusSeconds(10));
    when(stateService.pending("r1")).thenReturn(List.of(stale));

    RemoteToolDispatcher restarted = new RemoteToolDispatcher(broadcaster, om, stateService, 1000L);

    assertThat(restarted.pendingCalls("r1")).isEmpty();
  }

  @Test
  void registerAfterWorkerRestart_closesDurableCallsBeforeNewDispatch() {
    when(stateService.closeForWorkerRestart("r1")).thenReturn(1);

    dispatcher.registerAfterWorkerRestart("r1");

    assertThat(dispatcher.isRemote("r1")).isTrue();
    verify(stateService).closeForWorkerRestart("r1");
  }

  @Test
  void recoveredSession_doesNotClaimWorkerWaitUntilResumedWorkerDispatches() {
    when(stateService.closeForWorkerRestart("r1")).thenReturn(0);

    dispatcher.registerAfterWorkerRestart("r1");

    RemoteToolDispatcher.ReconnectStatus status = dispatcher.reconnectStatus("r1");
    assertThat(status.state()).isEqualTo("CONNECTED");
    assertThat(status.workerWaitRebound()).isFalse();
  }

  private void assertPermissionKind(String toolName, String expected) throws Exception {
    setUp();
    dispatcher.register("r1");
    doAnswer(
            inv -> {
              RunEvent ev = inv.getArgument(1);
              String callId = om.readTree(ev.payload()).get("callId").asText();
              dispatcher.complete("r1", callId, "{\"ok\":true,\"content\":\"ok\"}");
              return null;
            })
        .when(broadcaster)
        .emit(eq("r1"), any(RunEvent.class));

    dispatcher.dispatch("r1", "t1", toolName, "{}");

    ArgumentCaptor<RunEvent> cap = ArgumentCaptor.forClass(RunEvent.class);
    verify(broadcaster).emit(eq("r1"), cap.capture());
    JsonNode frame = om.readTree(cap.getValue().payload());
    assertThat(frame.get("permissionKind").asText()).isEqualTo(expected);
  }
}
