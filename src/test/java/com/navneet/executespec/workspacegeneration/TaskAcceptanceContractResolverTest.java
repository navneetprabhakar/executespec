package com.navneet.executespec.workspacegeneration;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.navneet.executespec.agent.Plan;
import com.navneet.executespec.agent.PlannedTask;
import com.navneet.executespec.agent.RequirementSpec;

import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TaskAcceptanceContractResolverTest {

  @TempDir Path workspace;

  private final TaskAcceptanceContractResolver resolver =
      new TaskAcceptanceContractResolver(new ObjectMapper());

  @Test
  void canonicalContractIsTypedSortedAndIndependentOfPlannerOrdering() {
    PlannedTask first =
        PlannedTask.builder()
            .id("T2")
            .title("Implement service")
            .description("Add behavior")
            .touchesFiles(List.of("src/Z.java", "src/A.java"))
            .build();
    PlannedTask reordered =
        first.toBuilder().touchesFiles(List.of("src/A.java", "src/Z.java")).build();

    TaskAcceptanceContract contract = resolver.resolve(first, 1);
    TaskAcceptanceContract same = resolver.resolve(reordered, 1);

    assertThat(contract.schemaVersion()).isEqualTo(1);
    assertThat(contract.taskId()).isEqualTo("T2");
    assertThat(contract.taskIndex()).isEqualTo(1);
    assertThat(contract.verificationPolicy()).isEqualTo("SERVER_RESOLVED_V1");
    assertThat(contract.buildRequirement()).isEqualTo("REQUIRED_NON_NOOP");
    assertThat(contract.testRequirement()).isEqualTo("REQUIRED");
    assertThat(contract.declaredTouchPaths()).containsExactly("src/A.java", "src/Z.java");
    assertThat(contract.digest()).isEqualTo(same.digest()).matches("[0-9a-f]{64}");
  }

  @Test
  void documentationOnlyTaskMayOmitTestsButActualCodeClassificationCannot() {
    PlannedTask documentation =
        PlannedTask.builder()
            .id("T1")
            .title("Documentation update")
            .description("Update README copy")
            .touchesFiles(List.of("README.md"))
            .build();
    PlannedTask code = documentation.toBuilder().touchesFiles(List.of("src/main/App.java")).build();

    assertThat(resolver.resolve(documentation, 0).testRequirement()).isEqualTo("OPTIONAL");
    assertThat(resolver.resolve(code, 0).testRequirement()).isEqualTo("REQUIRED");
  }

  @Test
  void authorityDigestBindsPlanGoalAndWorkspaceSelection() {
    PlannedTask task = PlannedTask.builder().id("T1").title("Task").build();
    Plan plan = Plan.builder().planTitle("Plan").tasks(List.of(task)).build();

    String baseline = resolver.authorityDigest(plan, "goal-a", "repo-a");

    assertThat(resolver.authorityDigest(plan, "goal-b", "repo-a")).isNotEqualTo(baseline);
    assertThat(resolver.authorityDigest(plan, "goal-a", "repo-b")).isNotEqualTo(baseline);
    assertThat(baseline).matches("[0-9a-f]{64}");
  }

  @Test
  void legacyDocumentationCorrectionStillProtectsAcceptedCodeAndTests() {
    PlannedTask code =
        PlannedTask.builder()
            .id("T1")
            .title("Implement library")
            .requiredArtifacts(List.of("main.py", "test_main.py"))
            .build();
    PlannedTask docs =
        PlannedTask.builder()
            .id("T2")
            .title("Update README documentation")
            .touchesFiles(List.of("README.md"))
            .requiredArtifacts(List.of("README.md"))
            .build();
    Plan plan = Plan.builder().tasks(List.of(code, docs)).build();
    TaskAcceptanceContract contract = resolver.resolveLegacyCorrection(docs, plan, 1, 1);
    assertThat(contract.schemaVersion()).isEqualTo(1);
    assertThat(contract.requiredPaths()).containsExactly("README.md", "main.py", "test_main.py");
    assertThat(contract.testRequirement()).isEqualTo("REQUIRED");
    assertThat(contract.digest()).isNotEqualTo(resolver.resolve(docs, 1).digest());
  }

  @Test
  void failureFirstContractFreezesGreenfieldCommandsAndChecksBeforeMutation() {
    PlannedTask task =
        PlannedTask.builder()
            .id("T1")
            .title("Build Python API")
            .description("Create a Python service with tests")
            .touchesFiles(List.of("tests/test_app.py", "src/app.py"))
            .requiredArtifacts(List.of("tests/test_app.py", "src/app.py"))
            .build();
    GreenfieldBaselinePlan baseline =
        new GreenfieldBaselineService().plan(workspace, task, WorkspaceOrigin.GREENFIELD);

    TaskAcceptanceContract contract = resolver.resolveFailureFirst(task, 0, workspace, baseline);
    TaskAcceptanceContract reordered =
        resolver.resolveFailureFirst(
            task.toBuilder().touchesFiles(List.of("src/app.py", "tests/test_app.py")).build(),
            0,
            workspace,
            baseline);

    assertThat(contract.schemaVersion()).isEqualTo(3);
    assertThat(contract.verificationPolicy()).isEqualTo("SERVER_RESOLVED_BOOTSTRAP_V3");
    assertThat(contract.runtimeSurface()).isEqualTo("PYTHON_LIBRARY");
    assertThat(contract.baselineKind()).isEqualTo("PYTHON");
    assertThat(contract.buildCommand().command()).isEqualTo("python3 -m compileall -q .");
    assertThat(contract.buildCommand().source()).isEqualTo("inferred:python");
    assertThat(contract.testCommand().command()).isEqualTo("python3 -m pytest -q");
    assertThat(contract.requiredPaths()).containsExactly("src/app.py", "tests/test_app.py");
    assertThat(contract.prefixChecks())
        .extracting(TaskAcceptanceContract.AcceptanceCheck::kind)
        .containsExactly("BUILD_COMMAND_AVAILABLE", "TEST_COMMAND_AVAILABLE");
    assertThat(contract.finalChecks())
        .extracting(TaskAcceptanceContract.AcceptanceCheck::kind)
        .containsExactly(
            "REPOSITORY_SCOPE",
            "REQUIRED_PATHS_PRESENT",
            "BOOTSTRAP_ARTIFACT_INTEGRITY",
            "MEANINGFUL_DIFF",
            "CANDIDATE_TEST_EVIDENCE",
            "BUILD_PASSED",
            "TESTS_PASSED");
    assertThat(contract.digest()).isEqualTo(reordered.digest()).matches("[0-9a-f]{64}");
  }

  @Test
  void laterPythonHttpTaskKeepsRuntimeProofWithoutBootstrappingAgain() throws Exception {
    var first =
        PlannedTask.builder()
            .id("T1")
            .title("Create health API")
            .description("GET /health")
            .touchesFiles(List.of("main.py"))
            .requiredArtifacts(List.of("main.py"))
            .build();
    var next =
        first.toBuilder().id("T2").title("Add items").description("Implement POST /items").build();
    var plan =
        Plan.builder()
            .planTitle("API")
            .runtimeSurface(Plan.RuntimeSurface.HTTP)
            .projectType("python")
            .tasks(List.of(first, next))
            .build();
    var service = new GreenfieldBaselineService();
    var bootstrap = service.plan(workspace, first, plan, WorkspaceOrigin.GREENFIELD);
    service.materialize(workspace, bootstrap);
    java.nio.file.Files.writeString(workspace.resolve("main.py"), "# synthetic");
    var later = service.plan(workspace, next, plan, WorkspaceOrigin.GREENFIELD);
    assertThat(later.greenfield()).isFalse();
    assertThat(later.filesToCreate()).isEqualTo(bootstrap.filesToCreate());
    var contract = resolver.resolveFailureFirst(next, plan, 1, workspace, later);
    assertThat(contract.runtimeSurface()).isEqualTo("HTTP_SERVICE");
    assertThat(contract.baselineKind()).isEqualTo("PYTHON");
    assertThat(contract.endpointExpectations()).contains("POST /items");
    assertThat(contract.requiredProofStrength())
        .isEqualTo(AcceptanceProofStrength.RUNTIME_CONTRACT);
  }

  @Test
  void httpContractFreezesOwnedMethodPathsAndRequiresRuntimeProof() {
    PlannedTask task =
        PlannedTask.builder()
            .id("T1")
            .title("Create health API")
            .description("Implement GET /health and POST /items")
            .touchesFiles(List.of("src/app.py", "openapi.yaml"))
            .requiredArtifacts(List.of("src/app.py", "openapi.yaml"))
            .meetsRequirements(List.of("R1"))
            .build();
    Plan plan =
        Plan.builder()
            .planTitle("API")
            .runtimeSurface(Plan.RuntimeSurface.HTTP)
            .projectType("python")
            .requirements(
                List.of(
                    new RequirementSpec(
                        "R1",
                        "GET /health returns readiness; POST /items creates an item",
                        RequirementSpec.RequirementKind.FUNCTIONAL)))
            .tasks(List.of(task))
            .build();
    GreenfieldBaselinePlan baseline =
        new GreenfieldBaselineService().plan(workspace, task, plan, WorkspaceOrigin.GREENFIELD);

    TaskAcceptanceContract contract =
        resolver.resolveFailureFirst(task, plan, 0, workspace, baseline);

    assertThat(contract.runtimeSurface()).isEqualTo("HTTP_SERVICE");
    assertThat(contract.requiredProofStrength())
        .isEqualTo(AcceptanceProofStrength.RUNTIME_CONTRACT);
    assertThat(contract.endpointExpectations()).containsExactly("GET /health", "POST /items");
    assertThat(contract.finalChecks())
        .extracting(TaskAcceptanceContract.AcceptanceCheck::kind)
        .doesNotContain("ENDPOINT_CONTRACT");
  }

  @Test
  void multiRepositoryContractFreezesAtomicScopesAndCombinedCommands() throws Exception {
    java.nio.file.Files.createDirectories(workspace.resolve("repos/api/.git"));
    java.nio.file.Files.createDirectories(workspace.resolve("repos/web/.git"));
    PlannedTask task =
        PlannedTask.builder()
            .id("T1")
            .title("Python API and Node client")
            .description("Change both sides of one interface")
            .touchesFiles(List.of("repos/api/src/app.py", "repos/web/src/client.mjs"))
            .requiredArtifacts(List.of("repos/api/src/app.py", "repos/web/src/client.mjs"))
            .build();
    GreenfieldBaselinePlan baseline =
        new GreenfieldBaselineService().plan(workspace, task, WorkspaceOrigin.MULTI_REPOSITORY);

    TaskAcceptanceContract contract = resolver.resolveFailureFirst(task, 0, workspace, baseline);

    assertThat(contract.baselineKind()).isEqualTo("MULTI_REPOSITORY");
    assertThat(contract.allowedRepositoryScopes()).containsExactly("repos/api", "repos/web");
    assertThat(contract.buildCommand().command())
        .isEqualTo(
            "(cd repos/api && python3 -m compileall -q .) && (cd repos/web && node --check"
                + " src/client.mjs)");
    assertThat(contract.buildCommand().source()).isEqualTo("inferred:changed-multi-root");
    assertThat(contract.testCommand().command())
        .isEqualTo(
            "(cd repos/api && python3 -m pytest -q)"
                + " && (cd repos/web && node --test"
                + " .executespec/bootstrap/test_acceptance.mjs)");
    assertThat(contract.testCommand().framework()).isEqualTo("MULTI");
  }

  @Test
  void frozenMultiRepositoryCommandsEqualThePostBaselineServerResolvers() throws Exception {
    java.nio.file.Files.createDirectories(workspace.resolve("repos/api"));
    java.nio.file.Files.createDirectories(workspace.resolve("repos/web"));
    try (Git ignored = Git.init().setDirectory(workspace.resolve("repos/api").toFile()).call();
        Git alsoIgnored = Git.init().setDirectory(workspace.resolve("repos/web").toFile()).call()) {
      PlannedTask task =
          PlannedTask.builder()
              .id("T1")
              .title("Python API and Node client")
              .description("Change both sides")
              .touchesFiles(List.of("repos/api/src/app.py", "repos/web/src/client.mjs"))
              .requiredArtifacts(List.of("repos/api/src/app.py", "repos/web/src/client.mjs"))
              .build();
      GreenfieldBaselineService baselines = new GreenfieldBaselineService();
      GreenfieldBaselinePlan baseline =
          baselines.plan(workspace, task, WorkspaceOrigin.MULTI_REPOSITORY);
      TaskAcceptanceContract contract = resolver.resolveFailureFirst(task, 0, workspace, baseline);

      baselines.materialize(workspace, baseline);

      var actualBuild =
          new com.navneet.executespec.smoketest.BuildCommandResolver().resolve(workspace, null);
      var actualTest =
          new com.navneet.executespec.smoketest.TestCommandResolver()
              .resolve(workspace)
              .orElseThrow();
      assertThat(contract.buildCommand().command()).isEqualTo(actualBuild.command());
      assertThat(contract.buildCommand().source()).isEqualTo(actualBuild.sourceDescription());
      assertThat(contract.testCommand().command()).isEqualTo(actualTest.command());
      assertThat(contract.testCommand().source()).isEqualTo(actualTest.source());
      assertThat(contract.testCommand().framework()).isEqualTo(actualTest.framework().name());
    }
  }
}
