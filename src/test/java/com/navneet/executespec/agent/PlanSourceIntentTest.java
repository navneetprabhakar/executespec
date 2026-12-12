package com.navneet.executespec.agent;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

class PlanSourceIntentTest {
  @Test
  void aSoleActionCannotRewriteAnotherResourcesOperation() {
    var producer = action("/api/orders/{orderId}/cancel");
    var unrelated = action("/api/payments/{id}/cancel");
    var nested = action("/api/orders/{id}/items/{id}/cancel");
    var matching = action("/api/orders/{id}/cancel");
    for (var candidate : List.of(unrelated, nested)) {
      assertThat(PlanApiContractEvidence.actionCompatibleProducer(List.of(producer), candidate))
          .isNull();
      assertThat(PlanApiTypedClientActionResolver.resolve(List.of(producer), candidate, null))
          .isNull();
    }
    assertThat(PlanApiContractEvidence.actionCompatibleProducer(List.of(producer), matching))
        .isEqualTo(producer);
    assertThat(PlanApiTypedClientActionResolver.resolve(List.of(producer), matching, null))
        .isEqualTo(producer);
  }

  private static PlanApiContractEvidence.ApiEvidence action(String path) {
    return new PlanApiContractEvidence.ApiEvidence(
        "T1",
        "POST",
        path,
        path,
        java.util.Set.of(),
        java.util.Set.of(),
        java.util.Set.of(),
        "cancel(id) POST " + path);
  }

  @Test
  void repositoryRevisionsAreReadAgainForEveryCandidate(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
    var versions = java.nio.file.Files.createDirectories(root.resolve("backend/alembic/versions"));
    var existing = java.nio.file.Files.writeString(versions.resolve("009_previous.py"), "original");
    assertThat(AlembicRevisionInventory.conflict(migration("009_previous.py"), root)).isPresent();
    assertThat(AlembicRevisionInventory.conflict(migration("002_add.py"), root)).isPresent();
    assertThat(AlembicRevisionInventory.conflict(migration("010_add.py"), root)).isEmpty();
    java.nio.file.Files.writeString(versions.resolve("010_other.py"), "new");
    assertThat(AlembicRevisionInventory.conflict(migration("010_add.py"), root)).isPresent();
    assertThat(java.nio.file.Files.readString(existing)).isEqualTo("original");
  }

  @Test
  void repositoryHeadControlsNewAssignmentsAndNonPythonModelsStayUntouched(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
    var versions = java.nio.file.Files.createDirectories(root.resolve("backend/alembic/versions"));
    java.nio.file.Files.writeString(versions.resolve("018_prior.py"), "prior");
    assertThat(PlanSafetyExecutionTextSupport.idempotencyMigrationPath(List.of(), root))
        .endsWith("019_add_idempotency_record.py");
    var task =
        PlannedTask.builder()
            .id("T1")
            .title("Model")
            .description("Add model")
            .touchesFiles(List.of("backend/app/models/person.py"))
            .build();
    var plan =
        Plan.builder()
            .requirements(
                List.of(
                    new RequirementSpec(
                        "R",
                        "Add an Alembic migration",
                        RequirementSpec.RequirementKind.FUNCTIONAL)))
            .tasks(List.of(task))
            .build();
    var result = PlanMigrationOwnershipReconciler.reconcile(plan, root);
    assertThat(result.tasks().getFirst().touchesFiles())
        .contains("backend/alembic/versions/019_person_schema.py");
    var other =
        plan.toBuilder()
            .tasks(
                List.of(task.toBuilder().touchesFiles(List.of("src/models/Person.java")).build()))
            .build();
    assertThat(
            PlanMigrationOwnershipReconciler.reconcile(other, root)
                .tasks()
                .getFirst()
                .touchesFiles())
        .containsExactly("src/models/Person.java");
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> AlembicRevisionInventory.maximum(root, "../alembic/versions/"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static Plan migration(String name) {
    return Plan.builder()
        .tasks(
            List.of(
                PlannedTask.builder()
                    .id("T1")
                    .title("Migration")
                    .description("Add a revision")
                    .touchesFiles(List.of("backend/alembic/versions/" + name))
                    .build()))
        .build();
  }

  @Test
  void placeholderProhibitionSurvivesConstraintLimit() {
    var constraints =
        new java.util.ArrayList<>(
            IntStream.range(0, 12).mapToObj(i -> "API producer contracts (binding) " + i).toList());
    constraints.add("Never ship a TODO or placeholder");
    constraints.add("TODO");
    var task =
        PlannedTask.builder()
            .id("T1")
            .title("API")
            .description("API producer")
            .hardConstraints(constraints)
            .build();
    assertThat(TaskExpansionPlanNormalizer.prioritizeHardConstraints(task))
        .hasSize(12)
        .contains("Never ship a TODO or placeholder")
        .doesNotContain("TODO");
  }

  @Test
  void sourceDirectionSurvivesConsolidation() {
    var plan =
        Plan.builder()
            .requirements(
                List.of(
                    new RequirementSpec(
                        "R1",
                        "Make the migration forward-only",
                        RequirementSpec.RequirementKind.FUNCTIONAL)))
            .build();
    String text =
        PlanSafetyMigrationSupport.normalizeOwnershipDescription(
            "Implement a forward-only migration",
            true,
            "alembic/versions/007_schema.py",
            "T1",
            PlanSafetyMigrationSupport.forwardOnly(plan));
    assertThat(text)
        .contains("forward-only", "007_schema.py")
        .doesNotContain("reversible", "reverse dependency");
  }

  @Test
  void allocateAfterExistingRevisionAndReuseExactAssignment() {
    var task =
        PlannedTask.builder()
            .id("T1")
            .title("Migration")
            .touchesFiles(List.of("api/alembic/versions/007_schema.py"))
            .build();
    String assigned = PlanSafetyExecutionTextSupport.idempotencyMigrationPath(List.of(task));
    assertThat(assigned).isEqualTo("api/alembic/versions/008_add_idempotency_record.py");
    assertThat(
            PlanSafetyExecutionTextSupport.idempotencyMigrationPath(
                List.of(task, task.toBuilder().touchesFiles(List.of(assigned)).build())))
        .isEqualTo(assigned);
  }
}
