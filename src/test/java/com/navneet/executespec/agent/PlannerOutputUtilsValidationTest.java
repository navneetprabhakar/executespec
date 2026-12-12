package com.navneet.executespec.agent;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.navneet.executespec.agent.RequirementSpec.RequirementKind;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for the Validation v3 / Pillar 1 planner requirement-graph validation. Migrated from
 * {@code PlannerAgentV2ValidationTest} (which was deleted alongside its agent in v2.6.2 slice 5b)
 * and now exercises the static {@link PlannerOutputUtils#validatePlan(Plan)} directly — no Spring
 * collaborators needed.
 */
class PlannerOutputUtilsValidationTest {

  private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(PlanStrategy.class)
  void neverDropsOverflowBeforeAdmission(PlanStrategy strategy) throws Exception {
    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    var root = mapper.createObjectNode();
    var tasks = root.putArray("tasks");
    for (int n = 0; n <= strategy.maxTasks(); n++)
      tasks.addObject().put("id", "T" + n).put("title", "Task " + n);
    var plan =
        PlannerOutputUtils.parsePlanFromArgs(
            root.toString(), Classification.MEDIUM, strategy, mapper);
    assertThat(plan.tasks()).hasSize(strategy.maxTasks() + 1);
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> AdmittedPlanFactory.create(plan, strategy.maxTasks(), false, "Build app"))
        .hasMessageContaining("task cap");
  }

  @Test
  void cleanPlanProducesNoViolations() {
    Plan plan =
        buildPlan(
            List.of(
                new RequirementSpec(
                    "R1", "POST /api/shorten accepts a URL", RequirementKind.FUNCTIONAL),
                new RequirementSpec(
                    "R2", "Slugs are 7 chars alphanumeric", RequirementKind.FUNCTIONAL),
                new RequirementSpec(
                    "R3", "Rate limit 10 req/min/IP", RequirementKind.NON_FUNCTIONAL),
                new RequirementSpec(
                    "R4", "Add unit tests for service layer", RequirementKind.TEST)),
            List.of(
                task("T1", "Scaffold service + model", List.of("R1", "R2")),
                task("T2", "Add rate limit middleware", List.of("R3")),
                task("T3", "Write unit tests", List.of("R4"))),
            Plan.RuntimeSurface.HTTP,
            Classification.MEDIUM);

    assertThat(PlannerOutputUtils.validatePlan(plan)).isEmpty();
  }

  @Test
  void skeletonRequirementCoverageIsValidatedWithoutExpandedBodies() {
    Plan skeleton =
        buildPlan(
            List.of(
                new RequirementSpec("R1", "Create warehouses", RequirementKind.FUNCTIONAL),
                new RequirementSpec("R2", "Deactivate warehouses", RequirementKind.FUNCTIONAL)),
            List.of(
                skeletonTask("T1", "Persist warehouses", List.of("R1")),
                skeletonTask("T2", "Expose warehouse lifecycle", List.of("R2"))),
            Plan.RuntimeSurface.HTTP,
            Classification.MULTI_TASK);

    assertThat(PlannerOutputUtils.validateRequirementCoverage(skeleton)).isEmpty();
  }

  @Test
  void skeletonRequirementCoverageRejectsFanOutWithoutOwnership() {
    Plan skeleton =
        buildPlan(
            List.of(
                new RequirementSpec("R1", "Create warehouses", RequirementKind.FUNCTIONAL),
                new RequirementSpec("R2", "Deactivate warehouses", RequirementKind.FUNCTIONAL)),
            List.of(
                skeletonTask("T1", "Persist warehouses", List.of()),
                skeletonTask("T2", "Expose warehouse lifecycle", List.of("R99"))),
            Plan.RuntimeSurface.HTTP,
            Classification.MULTI_TASK);

    assertThat(PlannerOutputUtils.validateRequirementCoverage(skeleton))
        .anyMatch(violation -> violation.contains("T1"))
        .anyMatch(violation -> violation.contains("R99"))
        .anyMatch(violation -> violation.contains("R1") && violation.contains("R2"));
  }

  @Test
  void emptyRequirementsListIsViolation() {
    Plan plan =
        buildPlan(
            List.of(),
            List.of(task("T1", "Do stuff", List.of())),
            Plan.RuntimeSurface.HTTP,
            Classification.MEDIUM);

    List<String> violations = PlannerOutputUtils.validatePlan(plan);
    assertThat(violations).hasSize(1);
    assertThat(violations.get(0)).contains("No requirements enumerated");
  }

  @Test
  void duplicateRequirementIdsFlagged() {
    Plan plan =
        buildPlan(
            List.of(
                new RequirementSpec("R1", "First", RequirementKind.FUNCTIONAL),
                new RequirementSpec("R1", "Second (dup)", RequirementKind.FUNCTIONAL)),
            List.of(task("T1", "Do R1", List.of("R1"))),
            Plan.RuntimeSurface.LIBRARY,
            Classification.MEDIUM);

    assertThat(PlannerOutputUtils.validatePlan(plan))
        .anyMatch(v -> v.contains("Duplicate requirement ids"));
  }

  @Test
  void uncoveredRequirementFlagged() {
    Plan plan =
        buildPlan(
            List.of(
                new RequirementSpec("R1", "Covered", RequirementKind.FUNCTIONAL),
                new RequirementSpec("R2", "Not covered by any task", RequirementKind.FUNCTIONAL),
                new RequirementSpec("R3", "Also missing", RequirementKind.FUNCTIONAL)),
            List.of(task("T1", "Only does R1", List.of("R1"))),
            Plan.RuntimeSurface.HTTP,
            Classification.MEDIUM);

    assertThat(PlannerOutputUtils.validatePlan(plan))
        .anyMatch(
            v -> v.contains("not covered by any task") && v.contains("R2") && v.contains("R3"));
  }

  @Test
  void unknownMeetsRequirementRefFlagged() {
    Plan plan =
        buildPlan(
            List.of(new RequirementSpec("R1", "A req", RequirementKind.FUNCTIONAL)),
            List.of(task("T1", "Do R1", List.of("R1")), task("T2", "Refs a ghost", List.of("R99"))),
            Plan.RuntimeSurface.HTTP,
            Classification.MEDIUM);

    assertThat(PlannerOutputUtils.validatePlan(plan))
        .anyMatch(v -> v.contains("unknown ids") && v.contains("R99"));
  }

  @Test
  void taskWithoutRequirementOwnershipIsRejectedAsLikelyInventedDeliverable() {
    Plan plan =
        buildPlan(
            List.of(new RequirementSpec("R1", "Implement POST /jobs", RequirementKind.FUNCTIONAL)),
            List.of(
                task("T1", "Implement POST /jobs and tests", List.of("R1")),
                task("T2", "Create unrequested OpenAPI specification", List.of())),
            Plan.RuntimeSurface.HTTP,
            Classification.MEDIUM);

    assertThat(PlannerOutputUtils.validatePlan(plan))
        .anyMatch(
            violation ->
                violation.contains("likely invented deliverables")
                    && violation.contains("T2")
                    && violation.contains("OpenAPI"));
  }

  @Test
  void unrequestedStandaloneOpenApiFileIsRejectedEvenWhenBundledIntoARealTask() {
    PlannedTask apiTask =
        PlannedTask.builder()
            .id("T1")
            .title("Implement routes, tests, and OpenAPI")
            .description("Implement POST /jobs and export openapi.yaml")
            .complexity(PlannedTask.Complexity.MEDIUM)
            .touchesFiles(List.of("src/routes.py", "tests/test_routes.py", "openapi.yaml"))
            .meetsRequirements(List.of("R1"))
            .build();
    Plan plan =
        buildPlan(
            List.of(new RequirementSpec("R1", "Implement POST /jobs", RequirementKind.FUNCTIONAL)),
            List.of(apiTask),
            Plan.RuntimeSurface.HTTP,
            Classification.MEDIUM);

    assertThat(PlannerOutputUtils.validatePlan(plan))
        .anyMatch(
            violation ->
                violation.contains("Unrequested OpenAPI/Swagger") && violation.contains("T1"));
  }

  @Test
  void explicitlyRequestedOpenApiFileIsAllowed() {
    PlannedTask apiTask =
        PlannedTask.builder()
            .id("T1")
            .title("Implement routes, tests, and OpenAPI")
            .description("Implement POST /jobs and export openapi.yaml")
            .complexity(PlannedTask.Complexity.MEDIUM)
            .touchesFiles(List.of("src/routes.py", "tests/test_routes.py", "openapi.yaml"))
            .meetsRequirements(List.of("R1", "R2"))
            .build();
    Plan plan =
        buildPlan(
            List.of(
                new RequirementSpec("R1", "Implement POST /jobs", RequirementKind.FUNCTIONAL),
                new RequirementSpec("R2", "Deliver openapi.yaml", RequirementKind.CONSTRAINT)),
            List.of(apiTask),
            Plan.RuntimeSurface.HTTP,
            Classification.MEDIUM);

    assertThat(PlannerOutputUtils.validatePlan(plan))
        .noneMatch(violation -> violation.contains("Unrequested OpenAPI/Swagger"));
  }

  @Test
  void backendContractDerivedFrontendClientAuthorizesStandaloneOpenApiFile() {
    PlannedTask apiTask =
        PlannedTask.builder()
            .id("T1")
            .title("Implement routes and typed frontend client")
            .description("Export openapi.yaml and generate the typed client from it")
            .complexity(PlannedTask.Complexity.MEDIUM)
            .touchesFiles(List.of("src/routes.py", "openapi.yaml", "frontend/src/api/types.ts"))
            .meetsRequirements(List.of("R1"))
            .build();
    Plan plan =
        buildPlan(
            List.of(
                new RequirementSpec(
                    "R1",
                    "Provide a typed frontend API client derived from the backend contract",
                    RequirementKind.CONSTRAINT)),
            List.of(apiTask),
            Plan.RuntimeSurface.HTTP,
            Classification.MEDIUM);

    assertThat(PlannerOutputUtils.validateScopeIntegrity(plan))
        .noneMatch(violation -> violation.contains("Unrequested OpenAPI/Swagger"));
  }

  @Test
  void runtimeOpenApiEndpointMentionDoesNotAuthorizeStandaloneSpecificationFile() {
    PlannedTask apiTask =
        PlannedTask.builder()
            .id("T1")
            .title("Implement routes and tests")
            .description("Implement POST /jobs and export openapi.yaml")
            .complexity(PlannedTask.Complexity.MEDIUM)
            .touchesFiles(List.of("src/routes.py", "tests/test_routes.py", "openapi.yaml"))
            .meetsRequirements(List.of("R1", "R2"))
            .build();
    Plan plan =
        buildPlan(
            List.of(
                new RequirementSpec("R1", "Implement POST /jobs", RequirementKind.FUNCTIONAL),
                new RequirementSpec(
                    "R2",
                    "Poll /openapi.json only to detect when the runtime server is ready",
                    RequirementKind.TEST)),
            List.of(apiTask),
            Plan.RuntimeSurface.HTTP,
            Classification.MEDIUM);

    assertThat(PlannerOutputUtils.validatePlan(plan))
        .anyMatch(violation -> violation.contains("Unrequested OpenAPI/Swagger"));
    assertThat(PlannerOutputUtils.validateScopeIntegrity(plan))
        .anyMatch(violation -> violation.contains("Unrequested OpenAPI/Swagger"));
  }

  @Test
  void httpSurfaceWithoutTestRequirementFlagged() {
    Plan plan =
        buildPlan(
            List.of(
                new RequirementSpec("R1", "POST /api/shorten", RequirementKind.FUNCTIONAL),
                new RequirementSpec("R2", "Rate limit", RequirementKind.NON_FUNCTIONAL)),
            List.of(
                task("T1", "Scaffold service", List.of("R1")),
                task("T2", "Add rate limiter", List.of("R2"))),
            Plan.RuntimeSurface.HTTP,
            Classification.MEDIUM);

    assertThat(PlannerOutputUtils.validatePlan(plan))
        .anyMatch(v -> v.contains("No test task") && v.contains("HTTP"));
  }

  @Test
  void httpSurfaceWithTestTitleTaskOk() {
    Plan plan =
        buildPlan(
            List.of(new RequirementSpec("R1", "POST /api/shorten", RequirementKind.FUNCTIONAL)),
            List.of(task("T1", "Scaffold service + unit tests", List.of("R1"))),
            Plan.RuntimeSurface.HTTP,
            Classification.MEDIUM);

    assertThat(PlannerOutputUtils.validatePlan(plan)).isEmpty();
  }

  @Test
  void singleShotBypassesTestTaskRule() {
    Plan plan =
        buildPlan(
            List.of(new RequirementSpec("R1", "Write fib.py", RequirementKind.FUNCTIONAL)),
            List.of(task("T1", "Implement", List.of("R1"))),
            Plan.RuntimeSurface.HTTP,
            Classification.SINGLE_SHOT);

    assertThat(PlannerOutputUtils.validatePlan(plan)).isEmpty();
  }

  @Test
  void staticWebSurfaceWithoutTestFlagged() {
    // RR-1220 — a multi-task (non single-shot) STATIC_WEB plan is a testable surface; a functional
    // static-web app with zero tests must be flagged, not blanket-exempt.
    Plan plan =
        buildPlan(
            List.of(new RequirementSpec("R1", "Render hero section", RequirementKind.FUNCTIONAL)),
            List.of(task("T1", "Write HTML", List.of("R1"))),
            Plan.RuntimeSurface.STATIC_WEB,
            Classification.MEDIUM);

    assertThat(PlannerOutputUtils.validatePlan(plan))
        .anyMatch(v -> v.contains("No test task") && v.contains("STATIC_WEB"));
  }

  @Test
  void staticWebSurfaceWithTestTaskOk() {
    // RR-1220 — a STATIC_WEB plan that actually plans tests satisfies the gate.
    Plan plan =
        buildPlan(
            List.of(new RequirementSpec("R1", "Render hero section", RequirementKind.FUNCTIONAL)),
            List.of(task("T1", "Write HTML and Jest tests", List.of("R1"))),
            Plan.RuntimeSurface.STATIC_WEB,
            Classification.MEDIUM);

    assertThat(PlannerOutputUtils.validatePlan(plan)).isEmpty();
  }

  @Test
  void substringTestDoesNotSatisfyTestGate() {
    // RR-1219 — "attestation" and negated "Do not add tests" must NOT satisfy the mandatory gate.
    Plan attestation =
        buildPlan(
            List.of(new RequirementSpec("R1", "POST /api/shorten", RequirementKind.FUNCTIONAL)),
            List.of(task("T1", "Add attestation support", List.of("R1"))),
            Plan.RuntimeSurface.HTTP,
            Classification.MEDIUM);
    assertThat(PlannerOutputUtils.validatePlan(attestation))
        .anyMatch(v -> v.contains("No test task"));

    Plan negated =
        buildPlan(
            List.of(new RequirementSpec("R1", "POST /api/shorten", RequirementKind.FUNCTIONAL)),
            List.of(task("T1", "Implement endpoint. Do not add tests.", List.of("R1"))),
            Plan.RuntimeSurface.HTTP,
            Classification.MEDIUM);
    assertThat(PlannerOutputUtils.validatePlan(negated)).anyMatch(v -> v.contains("No test task"));
  }

  @Test
  void genuineTestTaskSignalRecognized() {
    // RR-1219 — a real whole-word test signal still satisfies the gate.
    assertThat(PlannerOutputUtils.looksLikeGenuineTestTask("Write unit tests", "for the service"))
        .isTrue();
    assertThat(PlannerOutputUtils.looksLikeGenuineTestTask("Add attestation", "signed JWT"))
        .isFalse();
    assertThat(PlannerOutputUtils.looksLikeGenuineTestTask("Endpoint", "tests out of scope"))
        .isFalse();
  }

  @Test
  void legacyClassificationRetainsOverflowForAdmission() {
    Plan plan =
        PlannerOutputUtils.parsePlanFromArgs(
            planJsonWithTasks(8), Classification.MEDIUM, OBJECT_MAPPER);

    assertThat(plan.tasks()).hasSize(8);
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> AdmittedPlanFactory.create(plan, Classification.MEDIUM.maxTasks(), false, "spec"))
        .hasMessageContaining("task cap");
  }

  @Test
  void parsePlanUsesPlanStrategyCapWhenStrategyIsSupplied() {
    Plan plan =
        PlannerOutputUtils.parsePlanFromArgs(
            planJsonWithTasks(8), Classification.MEDIUM, PlanStrategy.MEDIUM, OBJECT_MAPPER);

    assertThat(plan.tasks()).hasSize(8);
  }

  private static PlannedTask task(String id, String title, List<String> meetsRequirements) {
    return PlannedTask.builder()
        .id(id)
        .title(title)
        .description(title)
        .complexity(PlannedTask.Complexity.MEDIUM)
        .meetsRequirements(meetsRequirements)
        .build();
  }

  private static PlannedTask skeletonTask(String id, String title, List<String> meetsRequirements) {
    return PlannedTask.builder()
        .id(id)
        .title(title)
        .description("")
        .complexity(PlannedTask.Complexity.MEDIUM)
        .meetsRequirements(meetsRequirements)
        .taskType(PlannedTask.TaskType.LEAF)
        .build();
  }

  private static Plan buildPlan(
      List<RequirementSpec> reqs,
      List<PlannedTask> tasks,
      Plan.RuntimeSurface surface,
      Classification classification) {
    return Plan.builder()
        .planTitle("t")
        .planSummary("s")
        .projectType("unknown")
        .runtimeSurface(surface)
        .classification(classification)
        .tasks(tasks)
        .requirements(reqs)
        .build();
  }

  private static String planJsonWithTasks(int taskCount) {
    StringBuilder tasks = new StringBuilder("[");
    for (int i = 1; i <= taskCount; i++) {
      if (i > 1) tasks.append(',');
      tasks
          .append("{\"id\":\"T")
          .append(i)
          .append("\",\"title\":\"Task ")
          .append(i)
          .append("\",\"description\":\"Task ")
          .append(i)
          .append("\",\"complexity\":\"LOW\",\"type\":\"LEAF\"}");
    }
    tasks.append(']');
    return "{\"planTitle\":\"t\",\"planSummary\":\"s\",\"projectType\":\"unknown\","
        + "\"runtimeSurface\":\"HTTP\",\"smokeTestStrategy\":\"BUILD\",\"tasks\":"
        + tasks
        + ",\"requirements\":[]}";
  }
}
