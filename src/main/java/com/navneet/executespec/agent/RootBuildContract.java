package com.navneet.executespec.agent;

import java.util.Locale;

/** Preserve the declared stack. A request for root scripts alone does not select a runtime. */
record RootBuildContract(boolean python, boolean npm, boolean browser, boolean packageScripts) {
  static RootBuildContract from(String requirements) {
    String text = requirements.toLowerCase(Locale.ROOT);
    boolean npm = text.contains("npm") || text.contains("react");
    boolean alternate = text.contains("pnpm") || text.contains("yarn") || text.contains("bun ");
    return new RootBuildContract(
        text.contains("python") || text.contains("fastapi"),
        npm && !alternate,
        text.contains("browser e2e") || text.contains("playwright"),
        npm || alternate || text.contains("vitest") || text.contains("package.json"));
  }

  String build() {
    String backend = python ? "check the declared Python backend" : "build the declared backend";
    String frontend =
        npm
            ? "run npm --prefix frontend run build"
            : "build the frontend using its declared tooling";
    return "Root ./build.sh must "
        + backend
        + " and "
        + frontend
        + " from the repository root using already-installed dependencies.";
  }

  String verification() {
    return "./run_tests.sh separately runs the required backend and frontend tests"
        + (browser ? " and required browser E2E suites" : "")
        + " exactly once.";
  }
}
