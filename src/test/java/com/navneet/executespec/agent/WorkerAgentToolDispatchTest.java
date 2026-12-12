package com.navneet.executespec.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.navneet.executespec.context.ContextStore;
import com.navneet.executespec.cost.RunCostTracker;
import com.navneet.executespec.engine.WorkerAgent;
import com.navneet.executespec.engine.WorkerResult;
import com.navneet.executespec.engine.WorkerTaskRequest;
import com.navneet.executespec.observability.Metrics;
import com.navneet.executespec.sse.SseBroadcaster;
import com.navneet.executespec.state.entity.PipelineRun;
import com.navneet.executespec.state.repository.PipelineRunRepository;
import com.navneet.executespec.tool.ExecutionContext;
import com.navneet.executespec.tool.Tool;
import com.navneet.executespec.tool.ToolRegistry;
import com.navneet.executespec.tool.ToolResult;
import com.navneet.executespec.tool.WorkerHistoryCompactor;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

/**
 * A5 (audit 2026-05-29) — pins the worker's tool-dispatch ROBUSTNESS paths, the gap the audit named
 * ("LLM-output parsing — malformed/partial JSON, not just happy-path fixtures"). The worker turns a
 * tool call with un-parseable JSON args, or a call to a tool that isn't registered, into an error
 * envelope the model can recover from on the next turn — it must NOT crash the loop. These pin that
 * the loop survives a malformed model response and reaches a clean terminal state.
 */
class WorkerAgentToolDispatchTest {

  private LlmRouter lastRouter;
  private ToolRegistry workerRegistry;

  private static AssistantMessage.ToolCall toolCall(String name, String args) {
    return new AssistantMessage.ToolCall("call_" + UUID.randomUUID(), "function", name, args);
  }

  private static ChatResponse responseWithCalls(AssistantMessage.ToolCall... calls) {
    AssistantMessage msg = AssistantMessage.builder().content("").toolCalls(List.of(calls)).build();
    return new ChatResponse(List.of(new Generation(msg)));
  }

  private static Tool okTool(String name) {
    return new Tool() {
      @Override
      public String name() {
        return name;
      }

      @Override
      public String description() {
        return "stub";
      }

      @Override
      public String inputSchema() {
        return "{\"type\":\"object\",\"additionalProperties\":false}";
      }

      @Override
      public ToolResult execute(JsonNode args, ExecutionContext ctx) {
        return new ToolResult.Ok("ok");
      }
    };
  }

  /**
   * @param unknownTool when non-null, registry.find returns null for this tool name.
   */
  private WorkerAgent newWorker(List<ChatResponse> seq, String unknownTool) {
    return newWorker(seq, unknownTool, mock(SseBroadcaster.class));
  }

  private WorkerAgent newWorker(
      List<ChatResponse> seq, String unknownTool, SseBroadcaster broadcaster) {
    return newWorker(seq, unknownTool, broadcaster, null);
  }

  private WorkerAgent newWorker(
      List<ChatResponse> seq,
      String unknownTool,
      SseBroadcaster broadcaster,
      WorkerHistoryCompactor historyCompactor) {
    return newWorker(seq, unknownTool, broadcaster, historyCompactor, List.of());
  }

  private WorkerAgent newWorker(
      List<ChatResponse> seq,
      String unknownTool,
      SseBroadcaster broadcaster,
      WorkerHistoryCompactor historyCompactor,
      List<org.springframework.ai.tool.ToolCallback> boundTools) {
    LlmRouter router = mock(LlmRouter.class);
    lastRouter = router;
    ToolRegistry registry = mock(ToolRegistry.class);
    workerRegistry = registry;
    ContextStore contextStore = mock(ContextStore.class);
    Metrics metrics = mock(Metrics.class);
    RunCostTracker costTracker = mock(RunCostTracker.class);
    PipelineRunRepository runRepo = mock(PipelineRunRepository.class);

    PipelineRun runRow = new PipelineRun();
    runRow.setHardCapUsd(null);
    lenient().when(runRepo.findById(anyString())).thenReturn(Optional.of(runRow));
    lenient()
        .when(costTracker.snapshot(anyString()))
        .thenReturn(new RunCostTracker.Snapshot(0, 0, 0, 0, 0.0, 0));
    // Declare the broad stub first, then the specific eq() override so it wins precedence for the
    // unknown-tool name (Mockito: last matching stub wins).
    lenient().when(registry.find(anyString())).thenAnswer(inv -> okTool(inv.getArgument(0)));
    if (unknownTool != null) {
      lenient().when(registry.find(eq(unknownTool))).thenReturn(null);
    }
    lenient().when(registry.bindForWorker(any())).thenReturn(boundTools);
    lenient()
        .when(registry.bindForWorker(any(ExecutionContext.class), anyString(), anyString()))
        .thenReturn(boundTools);
    lenient()
        .when(registry.bindForWorker(any(ExecutionContext.class), anyString(), anyString(), any()))
        .thenReturn(boundTools);

    ChatResponse first = seq.get(0);
    ChatResponse[] rest = seq.subList(1, seq.size()).toArray(new ChatResponse[0]);
    lenient().when(router.call(any())).thenReturn(first, rest);

    return new WorkerAgent(
        router,
        registry,
        new ObjectMapper(),
        contextStore,
        metrics,
        costTracker,
        runRepo,
        broadcaster,
        null,
        historyCompactor,
        // VBC (V235) — WorkspaceTestRunner; null = verify-before-complete gate off.
        null);
  }

  private static WorkerTaskRequest req() {
    return WorkerTaskRequest.builder()
        .provider("anthropic")
        .model("claude-haiku-4-5-20251001")
        .systemPrompt("system")
        .userPrompt("do thing")
        .context(new ExecutionContext("run-disp", "T1", Path.of("/tmp/ws-dispatch")))
        .maxIterations(40)
        .temperature(0.0)
        .maxTokensPerCall(4096)
        .build();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(
      value = com.navneet.executespec.engine.CodeChangeMode.class,
      names = {"BUILD", "PATCH"})
  void scriptedWorkerMustProduceExecutableBytes(
      com.navneet.executespec.engine.CodeChangeMode mode,
      @org.junit.jupiter.api.io.TempDir Path workspace)
      throws Exception {
    workspace = workspace.toRealPath();
    var file = workspace.resolve("src/Fixture.java");
    var original = "public class Fixture { public static int sum(int x,int y){ return x-y; } }";
    var expected = original.replace("x-y", "x+y");
    var reads = new com.navneet.executespec.tool.ReadFileStateStore();
    var sandbox = new com.navneet.executespec.tool.FileSandboxPolicy();
    var scanner = new com.navneet.executespec.security.CodeAbuseScanner();
    var secrets = new com.navneet.executespec.security.GeneratedSecretScanner();
    var events = mock(SseBroadcaster.class);
    var args = new ObjectMapper().createObjectNode().put("path", "src/Fixture.java");
    var context = new ExecutionContext("qualification-" + mode, "T1", workspace);
    Tool mutation;
    if (mode == com.navneet.executespec.engine.CodeChangeMode.PATCH) {
      java.nio.file.Files.createDirectories(file.getParent());
      java.nio.file.Files.writeString(file, original);
      reads.recordReadFromDisk(context.runId(), file);
      args.putArray("edits").addObject().put("oldStr", "return x-y;").put("newStr", "return x+y;");
      mutation =
          new com.navneet.executespec.tool.EditFileTool(
              sandbox, scanner, secrets, events, reads, null);
    } else {
      var lease =
          mock(com.navneet.executespec.integration.RunWorkspaceAuthorityService.Lease.class);
      org.mockito.Mockito.when(lease.runId()).thenReturn(context.runId());
      var lifecycle =
          mock(com.navneet.executespec.workspacegeneration.WorkspaceGenerationLifecycle.class);
      var prepared =
          new com.navneet.executespec.workspacegeneration.WorkspaceGenerationLifecycle.Prepared(
              UUID.randomUUID(), null, lease);
      context =
          context.withWorkspaceGenerationAuthority(
              new com.navneet.executespec.workspacegeneration.WorkspaceGenerationDispatchAuthority(
                  context.runId(),
                  "T1",
                  prepared,
                  com.navneet.executespec.workspacegeneration.WorkspaceGenerationDispatchAuthority
                      .Phase.MUTATION,
                  lifecycle));
      args.put("content", expected);
      mutation =
          new com.navneet.executespec.tool.WriteFileTool(
              sandbox, scanner, secrets, events, reads, null);
    }
    java.nio.file.Files.writeString(workspace.resolve("baseline.txt"), "unchanged");
    fixtureGit(workspace, "init", "-q");
    fixtureGit(workspace, "add", ".");
    fixtureGit(
        workspace,
        "-c",
        "user.name=Synthetic",
        "-c",
        "user.email=worker@example.test",
        "-c",
        "commit.gpgsign=false",
        "commit",
        "-qm",
        "synthetic baseline");
    var transaction = new com.navneet.executespec.integration.CorrectionWorkspaceTransaction();
    var baseline = transaction.begin(workspace);
    var worker =
        newWorker(
            List.of(
                responseWithCalls(toolCall(mutation.name(), args.toString())),
                responseWithCalls(toolCall("completeTask", "{}")),
                responseWithCalls(toolCall("completeTask", "{}"))),
            null,
            events);
    org.mockito.Mockito.when(workerRegistry.find(mutation.name())).thenReturn(mutation);
    var result =
        worker.run(req().toBuilder().context(context).changeMode(mode).maxIterations(5).build());
    assertThat(result.outcome()).isEqualTo(WorkerResult.Outcome.COMPLETED);
    assertThat(result.toolCallLog()).noneMatch(entry -> entry.contains("-> ERR"));
    // Only compile our exact synthetic source. The held-out check never enters worker context.
    assertThat(java.nio.file.Files.readString(file)).isEqualTo(expected);
    var classes = java.nio.file.Files.createDirectory(workspace.resolve("classes"));
    assertThat(
            javax.tools.ToolProvider.getSystemJavaCompiler()
                .run(null, null, null, "-proc:none", "-d", classes.toString(), file.toString()))
        .isZero();
    try (var loader =
        new java.net.URLClassLoader(new java.net.URL[] {classes.toUri().toURL()}, null)) {
      var sum = loader.loadClass("Fixture").getMethod("sum", int.class, int.class);
      assertThat(sum.invoke(null, -9, 4)).isEqualTo(-5);
      assertThat(sum.invoke(null, 12, 0)).isEqualTo(12);
    }
    assertThat(transaction.captureGeneration(workspace)).isNotEqualTo(baseline.generation());
    transaction.rollback(baseline);
    assertThat(transaction.captureGeneration(workspace)).isEqualTo(baseline.generation());
    if (mode == com.navneet.executespec.engine.CodeChangeMode.PATCH)
      assertThat(java.nio.file.Files.readString(file)).isEqualTo(original);
    else assertThat(file).doesNotExist();
    assertThat(classes).doesNotExist();
  }

  private static void fixtureGit(Path workspace, String... args) throws Exception {
    var command = new java.util.ArrayList<>(List.of("git", "-c", "core.hooksPath=/dev/null"));
    command.addAll(List.of(args));
    var process =
        new ProcessBuilder(command).directory(workspace.toFile()).redirectErrorStream(true).start();
    try {
      assertThat(process.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      assertThat(process.exitValue())
          .as(
              new String(
                  process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8))
          .isZero();
    } finally {
      process.destroyForcibly();
    }
  }

  @Test
  @DisplayName("malformed tool-call args → error envelope, loop recovers (no crash)")
  void malformed_tool_args_recovers() {
    WorkerAgent worker =
        newWorker(
            List.of(
                responseWithCalls(toolCall("readFile", "{ this is : not valid json")), // malformed
                responseWithCalls(toolCall("completeTask", "{\"summary\":\"done\"}"))), // recovers
            null);

    WorkerResult result = worker.run(req());

    assertEquals(
        WorkerResult.Outcome.COMPLETED,
        result.outcome(),
        "Un-parseable tool args must yield an INVALID_ARGS envelope the model recovers from, not a"
            + " crash.");
    assertTrue(
        result.toolCallLog().stream().anyMatch(s -> s.contains("readFile") && s.contains("-> ERR")),
        "Malformed tool args must be recorded as an ERR tool-call log entry for waste guards.");
  }

  @Test
  @DisplayName("production worker loop invokes headroom-aware context planner seam")
  void workerAlwaysPassesModelOutputAndBoundToolsToContextCompactor() {
    WorkerHistoryCompactor historyCompactor = mock(WorkerHistoryCompactor.class);
    lenient()
        .when(
            historyCompactor.compactIfNeeded(
                anyList(),
                anyString(),
                anyString(),
                any(ExecutionContext.class),
                anyLong(),
                anyString(),
                any(),
                anyList(),
                isNull()))
        .thenAnswer(invocation -> invocation.getArgument(0));
    WorkerAgent worker =
        newWorker(
            List.of(responseWithCalls(toolCall("completeTask", "{\"summary\":\"done\"}"))),
            null,
            mock(SseBroadcaster.class),
            historyCompactor);

    WorkerResult result = worker.run(req());

    assertEquals(WorkerResult.Outcome.COMPLETED, result.outcome());
    verify(historyCompactor)
        .compactIfNeeded(
            anyList(),
            eq("anthropic"),
            eq("claude-haiku-4-5-20251001"),
            any(ExecutionContext.class),
            eq(0L),
            eq("do thing"),
            eq(4096),
            anyList(),
            isNull());
  }

  @Test
  @DisplayName("headroom compactor and router receive the identical bound tool list")
  void workerKeepsHeadroomToolsAlignedWithRouterDispatch() {
    WorkerHistoryCompactor historyCompactor = mock(WorkerHistoryCompactor.class);
    lenient()
        .when(
            historyCompactor.compactIfNeeded(
                anyList(),
                anyString(),
                anyString(),
                any(ExecutionContext.class),
                anyLong(),
                anyString(),
                any(),
                anyList(),
                isNull()))
        .thenAnswer(invocation -> invocation.getArgument(0));
    List<org.springframework.ai.tool.ToolCallback> boundTools =
        List.of(
            mock(org.springframework.ai.tool.ToolCallback.class),
            mock(org.springframework.ai.tool.ToolCallback.class));
    WorkerAgent worker =
        newWorker(
            List.of(responseWithCalls(toolCall("completeTask", "{\"summary\":\"done\"}"))),
            null,
            mock(SseBroadcaster.class),
            historyCompactor,
            boundTools);

    WorkerResult result = worker.run(req());

    assertEquals(WorkerResult.Outcome.COMPLETED, result.outcome());
    ArgumentCaptor<List> compactorTools = ArgumentCaptor.forClass(List.class);
    verify(historyCompactor)
        .compactIfNeeded(
            anyList(),
            eq("anthropic"),
            eq("claude-haiku-4-5-20251001"),
            any(ExecutionContext.class),
            anyLong(),
            eq("do thing"),
            eq(4096),
            compactorTools.capture(),
            isNull());
    ArgumentCaptor<LlmRequest> routerRequest = ArgumentCaptor.forClass(LlmRequest.class);
    verify(lastRouter).call(routerRequest.capture());
    assertThat(compactorTools.getValue()).isSameAs(routerRequest.getValue().toolsOverride());
    assertThat(routerRequest.getValue().toolsOverride()).containsExactlyElementsOf(boundTools);
  }

  @Test
  @DisplayName("call to an unregistered tool → error envelope, loop recovers (no crash)")
  void unknown_tool_recovers() {
    WorkerAgent worker =
        newWorker(
            List.of(
                responseWithCalls(
                    toolCall("bogusTool", "{}")), // not registered → find() returns null
                responseWithCalls(toolCall("completeTask", "{\"summary\":\"done\"}"))),
            "bogusTool");

    WorkerResult result = worker.run(req());

    assertEquals(
        WorkerResult.Outcome.COMPLETED,
        result.outcome(),
        "An unknown-tool call must yield an error envelope the model recovers from, not a crash.");
    assertTrue(
        result.toolCallLog().stream()
            .anyMatch(s -> s.contains("bogusTool") && s.contains("-> ERR")),
        "Unknown tool calls must be recorded as ERR tool-call log entries for waste guards.");
  }

  @Test
  @DisplayName("completeTask before a sibling tool call → sibling paired as SUPERSEDED (C2)")
  void completeTask_pairs_trailing_siblings() {
    // A single assistant turn that emits completeTask AND a trailing readFile. completeTask
    // short-circuits the batch, so the readFile is never executed — C2 must still pair it with a
    // synthetic tool_result so the persisted history has no dangling tool_use.
    WorkerAgent worker =
        newWorker(
            List.of(
                responseWithCalls(
                    toolCall("completeTask", "{\"summary\":\"done\"}"),
                    toolCall("readFile", "{\"path\":\"x\"}"))),
            null);

    WorkerResult result = worker.run(req());

    assertEquals(WorkerResult.Outcome.COMPLETED, result.outcome());
    assertTrue(
        result.toolCallLog().stream()
            .anyMatch(s -> s.contains("readFile") && s.contains("SUPERSEDED")),
        "A sibling tool call after completeTask must be paired (SUPERSEDED) so the persisted"
            + " history carries a tool_result for every tool_use the assistant emitted.");
  }

  @Test
  @DisplayName(
      "pure read-only batch dispatches all calls via the C1 parallel path (correct results)")
  void pure_read_batch_parallel() {
    // [readFile, searchFiles] is an all-read-only batch (>=2) → maybeParallelReadDispatch runs both
    // concurrently and the loop consumes the cached envelopes; results must be correct + complete.
    SseBroadcaster broadcaster = mock(SseBroadcaster.class);
    WorkerAgent worker =
        newWorker(
            List.of(
                responseWithCalls(
                    toolCall("readFile", "{\"path\":\"a\"}"),
                    toolCall("searchFiles", "{\"pattern\":\"x\"}")),
                responseWithCalls(toolCall("completeTask", "{\"summary\":\"done\"}"))),
            null,
            broadcaster);

    WorkerResult result = worker.run(req());

    assertEquals(WorkerResult.Outcome.COMPLETED, result.outcome());
    assertTrue(
        result.toolCallLog().stream().anyMatch(s -> s.contains("readFile")),
        "the parallel-dispatched readFile must still be recorded in the tool log in order");
    assertTrue(
        result.toolCallLog().stream().anyMatch(s -> s.contains("searchFiles")),
        "the parallel-dispatched searchFiles must still be recorded in the tool log in order");
    assertTrue(
        result.toolCallLog().stream().anyMatch(s -> s.contains("readFile") && s.contains("-> OK")),
        "the parallel-dispatched readFile must be recorded as an OK tool-call log entry");
    assertTrue(
        result.toolCallLog().stream()
            .anyMatch(s -> s.contains("searchFiles") && s.contains("-> OK")),
        "the parallel-dispatched searchFiles must be recorded as an OK tool-call log entry");
    verify(broadcaster)
        .emit(
            anyString(),
            argThat(
                event ->
                    event != null
                        && "LOG".equals(event.type())
                        && event.payload().contains("Parallel read batch done")
                        && event.payload().contains("readFile=ok")
                        && event.payload().contains("searchFiles=ok")));
  }
}
