package com.navneet.executespec.validator.language;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.List;

import com.navneet.executespec.validator.execution.EslintOutputParser;
import com.navneet.executespec.validator.execution.GenericTestOutputParser;
import com.navneet.executespec.validator.execution.ProcessExecutor;
import com.navneet.executespec.validator.execution.ProcessExecutor.ProcessCommand;
import com.navneet.executespec.validator.execution.ProcessExecutor.ProcessResult;
import com.navneet.executespec.validator.model.GateResult;
import com.navneet.executespec.validator.model.ValidationError;
import com.navneet.executespec.validator.model.ValidationGate;

import lombok.RequiredArgsConstructor;

/** Common ESLint and sibling-test gates. Compiler selection stays language-specific. */
@RequiredArgsConstructor
abstract class AbstractNodeToolchain implements LanguageToolchain {
  protected final ProcessExecutor processExecutor;
  private final EslintOutputParser eslintOutputParser;
  private final GenericTestOutputParser testOutputParser;

  protected abstract TestFile testFile(String name);

  protected record TestFile(String stem, String extension) {}

  @Override
  public GateResult lintCheck(Path projectRoot, Path filePath, Duration timeout) {
    boolean hasConfig =
        Files.exists(projectRoot.resolve(".eslintrc.json"))
            || Files.exists(projectRoot.resolve(".eslintrc.js"))
            || Files.exists(projectRoot.resolve(".eslintrc.cjs"))
            || Files.exists(projectRoot.resolve("eslint.config.js"))
            || Files.exists(projectRoot.resolve("eslint.config.mjs"));

    if (!hasConfig) {
      return GateResult.unmeasured(ValidationGate.LINT, "No ESLint config found");
    }

    ProcessResult result =
        processExecutor.execute(
            ProcessCommand.builder()
                .args(
                    List.of(
                        "npx",
                        "eslint",
                        "--format",
                        "compact",
                        projectRoot.resolve(filePath).toString()))
                .workingDir(projectRoot)
                .timeout(timeout)
                .build());

    List<ValidationError> errors =
        result.isSuccess() ? Collections.emptyList() : eslintOutputParser.parse(result.getOutput());

    return GateResult.builder()
        .gate(ValidationGate.LINT)
        .passed(result.isSuccess())
        .duration(result.getDuration())
        .errors(errors)
        .rawOutput(result.getOutput())
        .build();
  }

  @Override
  public GateResult unitTest(Path projectRoot, Path filePath, Duration timeout) {
    String testRunnerCmd =
        Files.exists(projectRoot.resolve("vitest.config.ts"))
                || Files.exists(projectRoot.resolve("vitest.config.js"))
            ? "vitest"
            : "jest";

    String fileName = filePath.getFileName().toString();
    var sibling = testFile(fileName);
    String baseName = sibling.stem();
    String ext = sibling.extension();
    Path testDir = filePath.getParent();
    Path testFilePath =
        (testDir != null ? testDir : Path.of("")).resolve(baseName + ".test." + ext);
    Path specFilePath =
        (testDir != null ? testDir : Path.of("")).resolve(baseName + ".spec." + ext);

    boolean testExists =
        Files.exists(projectRoot.resolve(testFilePath))
            || Files.exists(projectRoot.resolve(specFilePath));

    if (!testExists) {
      return GateResult.unmeasured(ValidationGate.UNIT_TEST, "No test file found for " + fileName);
    }

    String actualTestFile =
        Files.exists(projectRoot.resolve(testFilePath))
            ? testFilePath.toString()
            : specFilePath.toString();

    ProcessResult result =
        processExecutor.execute(
            ProcessCommand.builder()
                .args(List.of("npx", testRunnerCmd, "--run", actualTestFile))
                .workingDir(projectRoot)
                .timeout(timeout)
                .build());

    List<ValidationError> errors =
        result.isSuccess() ? Collections.emptyList() : testOutputParser.parse(result.getOutput());

    return GateResult.builder()
        .gate(ValidationGate.UNIT_TEST)
        .passed(result.isSuccess())
        .duration(result.getDuration())
        .errors(errors)
        .rawOutput(result.getOutput())
        .build();
  }
}
