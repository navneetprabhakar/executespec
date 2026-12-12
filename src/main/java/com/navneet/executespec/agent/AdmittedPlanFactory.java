package com.navneet.executespec.agent;

import java.util.List;

/** Final admission is independent of which bounded repair last replaced the candidate. */
final class AdmittedPlanFactory {
  private AdmittedPlanFactory() {}

  static Plan create(Plan candidate, int cap, boolean skeleton, String spec) {
    Plan plan = SingleShotArtifactContract.bindRequiredPaths(candidate, spec);
    if (plan.tasks().size() > cap) {
      throw new IllegalStateException(
          "Repaired plan exceeded task cap: " + plan.tasks().size() + " > " + cap);
    }
    List<String> violations =
        skeleton
            ? PlannerOutputUtils.validateRequirementCoverage(plan)
            : PlannerOutputUtils.validateScopeIntegrity(plan);
    if (!violations.isEmpty())
      throw new IllegalStateException(
          "Invalid plan after repair: " + String.join("; ", violations));
    return plan;
  }
}
