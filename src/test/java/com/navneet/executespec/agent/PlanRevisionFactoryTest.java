package com.navneet.executespec.agent;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

class PlanRevisionFactoryTest {
  @Test
  void preservesEveryFieldOutsideTheRevision() {
    var original =
        PlannedTask.builder()
            .id("T2")
            .title("CLI")
            .description("old")
            .taskType(PlannedTask.TaskType.EPIC)
            .complexity(PlannedTask.Complexity.HIGH)
            .hardConstraints(List.of("use Java"))
            .touchesFiles(List.of("cli.java"))
            .dependsOn(List.of("T1"))
            .requiredArtifacts(List.of("cli.jar"))
            .meetsRequirements(List.of("R"))
            .build();
    var plan =
        Plan.builder()
            .planTitle("CLI")
            .planSummary("summary")
            .projectType("java")
            .tasks(List.of(original))
            .buildCommand("mvn package")
            .runtimeSurface(Plan.RuntimeSurface.CLI)
            .classification(Classification.SINGLE_SHOT)
            .smokeTestStrategy(Plan.SmokeTestStrategy.TEST_SUITE)
            .requirements(
                List.of(
                    new RequirementSpec(
                        "R", "Deliver CLI", RequirementSpec.RequirementKind.FUNCTIONAL)))
            .build();
    var described = PlanRevisionFactory.copyTask(original, "new");
    assertThat(described.description()).isEqualTo("new");
    assertThat(described)
        .usingRecursiveComparison()
        .ignoringFields("description")
        .isEqualTo(original);
    var constrained = PlanRevisionFactory.copyTask(original, "new", List.of("offline"));
    assertThat(constrained.hardConstraints()).containsExactly("offline");
    assertThat(constrained)
        .usingRecursiveComparison()
        .ignoringFields("hardConstraints")
        .isEqualTo(described);
    var moved =
        PlanRevisionFactory.copyTask(original, "new", List.of("Main.java"), List.of("offline"));
    assertThat(moved.touchesFiles()).containsExactly("Main.java");
    assertThat(moved)
        .usingRecursiveComparison()
        .ignoringFields("touchesFiles")
        .isEqualTo(constrained);
    var updated = PlanRevisionFactory.copyPlan(plan, List.of(moved));
    assertThat(updated.tasks()).containsExactly(moved);
    assertThat(updated).usingRecursiveComparison().ignoringFields("tasks").isEqualTo(plan);
    assertThat(plan.tasks()).containsExactly(original);
    assertThat(original.description()).isEqualTo("old");
  }
}
