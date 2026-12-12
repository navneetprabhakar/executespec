package com.navneet.executespec.agent;

import java.util.List;

/** Rebuilds only the fields owned by each normalization step, retaining all other evidence. */
final class PlanRevisionFactory {
  private PlanRevisionFactory() {}

  static Plan copyPlan(Plan source, List<PlannedTask> tasks) {
    return source.toBuilder().tasks(tasks).build();
  }

  static PlannedTask copyTask(PlannedTask source, String description) {
    return source.toBuilder().description(description).build();
  }

  static PlannedTask copyTask(PlannedTask source, String description, List<String> constraints) {
    return source.toBuilder().description(description).hardConstraints(constraints).build();
  }

  static PlannedTask copyTask(
      PlannedTask source, String description, List<String> files, List<String> constraints) {
    return source.toBuilder()
        .description(description)
        .touchesFiles(files)
        .hardConstraints(constraints)
        .build();
  }
}
