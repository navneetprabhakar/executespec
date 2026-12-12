package com.navneet.executespec.workspacegeneration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.navneet.executespec.deployment.GcsTaskCheckpointService;
import com.navneet.executespec.integration.CorrectionWorkspaceTransaction;
import com.navneet.executespec.integration.RunWorkspaceAuthorityService;
import com.navneet.executespec.sandbox.SandboxCommandJournalStore;
import com.navneet.executespec.smoketest.*;
import com.navneet.executespec.state.repository.PipelineRunMutationRepository;
import com.navneet.executespec.state.repository.PipelineRunRepository;
import com.navneet.executespec.testgen.model.TestExecutionSummary;
import com.navneet.executespec.tool.*;

import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Real factories and persistence; only external execution/filesystem attestation are substituted.
 */
public final class UnavailableVerificationReceiptFixture {
  private UnavailableVerificationReceiptFixture() {}

  public static void assertPersistence(ApplicationContext app, Path root) throws Exception {
    var disposable = mock(DisposableVerificationWorkspaceService.class);
    doThrow(
            new DisposableVerificationWorkspaceService.DisposableVerificationException(
                DisposableVerificationWorkspaceService.FailureKind.MATERIALIZATION_FAILED,
                "synthetic unavailable environment"))
        .when(disposable)
        .execute(any(), any(), any());
    var contract =
        new TaskAcceptanceContract(
            1,
            "T1",
            0,
            "SERVER_RESOLVED_V1",
            "REQUIRED_NON_NOOP",
            "OPTIONAL",
            List.of("README.md"),
            "a".repeat(64));
    var none =
        new TaskAcceptanceDisposableRunner(disposable, new ObjectMapper())
            .verify(
                new ExecutionContext("synthetic", "T1", root),
                contract,
                ignored -> {
                  throw new AssertionError("Unavailable environment must not execute verifier");
                });
    assertThat(none.achievedProofStrength()).isEqualTo("NONE");
    persist(app, root, none);
    persist(
        app, root, pythonRuntimeUnavailable(Files.createTempDirectory(root, "python-receipt-")));
  }

  static WorkspaceGenerationLifecycle.Verification pythonRuntimeUnavailable(Path root)
      throws Exception {
    Files.writeString(root.resolve("app.py"), "# synthetic product fixture\n");
    var build = mock(BuildCommandResolver.class);
    var tests = mock(TestCommandResolver.class);
    var buildTool = mock(BuildProjectTool.class);
    var runner = mock(WorkspaceTestRunner.class);
    var runtime = mock(PythonHttpRuntimeAcceptanceService.class);
    var disposable = mock(DisposableVerificationWorkspaceService.class);
    var buildCommand =
        BuildCommand.builder()
            .command("python -m compileall app.py")
            .timeoutSeconds(300)
            .sourceDescription("python")
            .build();
    var testCommand =
        new TestCommandResolver.TestCommand(
            "python -m pytest", 600, TestCommandResolver.Framework.PYTEST, "pytest");
    when(build.resolve(root, null)).thenReturn(buildCommand);
    when(tests.resolve(root)).thenReturn(Optional.of(testCommand));
    String output =
        "command=python -m compileall app.py\ncwd=/workspace\nsource=python\nexit=0\noutput:\n";
    when(buildTool.executeForVerification(any()))
        .thenReturn(
            new BuildExecutionEvidence(
                BuildExecutionEvidence.Disposition.EXECUTED,
                BuildVerificationResult.parse(output),
                output,
                null,
                "VERIFICATION_SANDBOX",
                false));
    var detail =
        new WorkspaceTestRunner.DetailedResult(
            TestExecutionSummary.builder().totalTests(2).passed(2).build(),
            "2 passed",
            testCommand.command(),
            0);
    when(runner.executeTests(any(ExecutionContext.class)))
        .thenReturn(
            new WorkspaceTestRunner.ExecutionEvidence(
                WorkspaceTestRunner.ExecutionStatus.PASSED,
                detail,
                null,
                testCommand.command(),
                true));
    when(runtime.verify(any(ExecutionContext.class)))
        .thenReturn(
            new PythonHttpRuntimeAcceptanceService.Result(
                PythonHttpRuntimeAcceptanceService.Status.UNAVAILABLE,
                false,
                false,
                0,
                0,
                0,
                0,
                "synthetic runtime unavailable",
                Map.of("runtimeCommand", PythonHttpRuntimeAcceptanceService.RUNTIME_COMMAND)));
    when(disposable.execute(any(), any(), any()))
        .thenAnswer(
            invocation -> {
              Function<ExecutionContext, Object> work = invocation.getArgument(2);
              return new DisposableVerificationWorkspaceService.Execution<>(
                  work.apply(invocation.getArgument(0)),
                  "generation",
                  "generation",
                  1,
                  1,
                  "before",
                  "after",
                  0,
                  Duration.ZERO,
                  true);
            });
    var contract =
        new TaskAcceptanceContract(
            2,
            "T1",
            0,
            "SERVER_RESOLVED_FAILURE_FIRST_V2",
            "REQUIRED_NON_NOOP",
            "REQUIRED",
            List.of("app.py"),
            "HTTP_SERVICE",
            "PYTHON",
            new TaskAcceptanceContract.ResolvedCommand(
                buildCommand.command(), 300, "python", "PYTHON"),
            new TaskAcceptanceContract.ResolvedCommand(
                testCommand.command(), 600, "pytest", "PYTEST"),
            List.of("app.py"),
            List.of(),
            List.of("GET /health"),
            true,
            List.of("."),
            List.of(),
            List.of(),
            "a".repeat(64));
    var lease = mock(RunWorkspaceAuthorityService.Lease.class);
    when(lease.runId()).thenReturn("synthetic");
    var prepared = new WorkspaceGenerationLifecycle.Prepared(UUID.randomUUID(), null, lease);
    var context =
        new ExecutionContext("synthetic", "T1", root)
            .withWorkspaceGenerationAuthority(
                new WorkspaceGenerationDispatchAuthority(
                    "synthetic",
                    "T1",
                    prepared,
                    WorkspaceGenerationDispatchAuthority.Phase.VERIFICATION,
                    mock(WorkspaceGenerationLifecycle.class)));
    var result =
        new TaskAcceptanceVerifier(
                build,
                tests,
                buildTool,
                runner,
                runtime,
                new ObjectMapper(),
                new TaskAcceptanceDisposableRunner(disposable, new ObjectMapper()))
            .verify(context, contract, List.of("app.py"));
    verify(runtime).verify(any(ExecutionContext.class));
    assertThat(result.outcome()).isEqualTo("UNAVAILABLE");
    assertThat(result.testsExecuted()).isTrue();
    assertThat(result.testsPassed()).isEqualTo(2);
    return result;
  }

  private static void persist(
      ApplicationContext app, Path root, WorkspaceGenerationLifecycle.Verification result) {
    var jdbc = app.getBean(JdbcTemplate.class);
    var tx = app.getBean(PlatformTransactionManager.class);
    String runId = "receipt-" + UUID.randomUUID();
    UUID attemptId = UUID.randomUUID();
    UUID token = UUID.randomUUID();
    String before = "b".repeat(64), candidate = "c".repeat(64);
    jdbc.update("INSERT INTO pipeline_run(run_id,status) VALUES (?, 'WORKING')", runId);
    jdbc.update(
        "INSERT INTO agent_task(task_id,run_id,status,recovery_attempt,started_at) VALUES"
            + " (?,?,'WORKING',0,NOW())",
        runId + "_T1",
        runId);
    jdbc.update(
        "INSERT INTO"
            + " run_workspace_authority(run_id,authority_type,owner_token,lease_expires_at,heartbeat_at)"
            + " VALUES (?,'BUILD_GENERATION',?,NOW()+interval '10 minutes',NOW())",
        runId,
        token);
    WorkspaceGenerationPostgresFixture.insertPrepared(
        jdbc,
        attemptId,
        runId,
        "T1",
        0,
        1,
        root.toString(),
        token,
        before,
        "[]",
        "d".repeat(64),
        "a".repeat(64),
        "{}",
        "e".repeat(64),
        "GCS",
        "gs://synthetic-fixture/checkpoint",
        "f".repeat(64));
    jdbc.update(
        "UPDATE pipeline_run SET accepted_workspace_generation=?,accepted_task_index=-1 WHERE"
            + " run_id=?",
        before,
        runId);
    jdbc.update("UPDATE workspace_generation_attempt SET state='MUTATING' WHERE id=?", attemptId);
    jdbc.update(
        "UPDATE workspace_generation_attempt SET state='VERIFYING',candidate_generation=? WHERE"
            + " id=?",
        candidate,
        attemptId);
    var lease = mock(RunWorkspaceAuthorityService.Lease.class);
    when(lease.ownerToken()).thenReturn(token);
    var checkpoint =
        new CorrectionWorkspaceTransaction.Checkpoint(
            root,
            List.of(
                new CorrectionWorkspaceTransaction.RepositoryCheckpoint(
                    root, "1".repeat(40), "2".repeat(40))));
    var workspaces = mock(CorrectionWorkspaceTransaction.class);
    when(workspaces.currentGeneration(any(), any())).thenReturn(candidate);
    var lifecycle =
        new WorkspaceGenerationLifecycle(
            app.getBean(WorkspaceGenerationAttemptRepository.class),
            app.getBean(WorkspaceGenerationAdmissionStore.class),
            app.getBean(WorkspaceGenerationVerificationReceiptRepository.class),
            app.getBean(PipelineRunRepository.class),
            app.getBean(PipelineRunMutationRepository.class),
            app.getBean(RunWorkspaceAuthorityService.class),
            workspaces,
            app.getBean(ObjectMapper.class),
            app.getBean(GcsTaskCheckpointService.class),
            app.getBean(WorkspaceGenerationRecoveryService.class),
            app.getBean(WorkspaceGenerationRollbackService.class),
            app.getBean(WorkspaceIgnoredArtifactGuard.class),
            app.getBean(BuildEnvironmentReceiptStore.class),
            app.getBean(WorkspaceGenerationStepStore.class),
            app.getBean(SandboxCommandJournalStore.class),
            tx);
    UUID receipt =
        new TransactionTemplate(tx)
            .execute(
                status ->
                    lifecycle.recordVerification(
                        new WorkspaceGenerationLifecycle.Prepared(attemptId, checkpoint, lease),
                        result));
    var persisted =
        app.getBean(WorkspaceGenerationVerificationReceiptRepository.class)
            .findById(receipt)
            .orElseThrow();
    assertThat(persisted.getOutcome()).isEqualTo("UNAVAILABLE");
    assertThat(persisted.isTestsExecuted()).isEqualTo(result.testsExecuted());
    assertThat(persisted.getTestsPassed()).isEqualTo(result.testsPassed());
    assertThat(
            jdbc.queryForObject(
                "SELECT state FROM workspace_generation_attempt WHERE id=?",
                String.class,
                attemptId))
        .isEqualTo("VERIFYING");
    assertThat(
            jdbc.queryForObject(
                "SELECT accepted_workspace_generation FROM pipeline_run WHERE run_id=?",
                String.class,
                runId))
        .isEqualTo(before);
  }
}
