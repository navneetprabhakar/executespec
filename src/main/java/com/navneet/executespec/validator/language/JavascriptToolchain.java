package com.navneet.executespec.validator.language;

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
import com.navneet.executespec.validator.model.Language;
import com.navneet.executespec.validator.model.ValidationError;
import com.navneet.executespec.validator.model.ValidationGate;

import org.springframework.stereotype.Component;

/** Toolchain for plain JavaScript (.js, .mjs, .cjs) validation. */
@Component
public class JavascriptToolchain extends AbstractNodeToolchain {

  public JavascriptToolchain(
      ProcessExecutor executor, EslintOutputParser eslint, GenericTestOutputParser tests) {
    super(executor, eslint, tests);
  }

  @Override
  protected TestFile testFile(String name) {
    return new TestFile(name.replaceFirst("\\.(js|mjs|cjs)$", ""), "js");
  }

  @Override
  public Language getLanguage() {
    return Language.JAVASCRIPT;
  }

  @Override
  public GateResult syntaxCheck(Path projectRoot, Path filePath, Duration timeout) {
    // Use node --check to verify syntax (works for both CJS and ESM in Node 20)
    ProcessResult result =
        processExecutor.execute(
            ProcessCommand.builder()
                .args(List.of("node", "--check", projectRoot.resolve(filePath).toString()))
                .workingDir(projectRoot)
                .timeout(timeout)
                .build());

    return GateResult.builder()
        .gate(ValidationGate.SYNTAX)
        .passed(result.isSuccess())
        .duration(result.getDuration())
        .errors(
            result.isSuccess()
                ? Collections.emptyList()
                : List.of(
                    ValidationError.builder()
                        .message("Syntax error: " + result.getOutput())
                        .file(filePath.toString())
                        .build()))
        .rawOutput(result.getOutput())
        .build();
  }

  @Override
  public GateResult typeCheck(Path projectRoot, Path filePath, Duration timeout) {
    // JS files don't usually have a separate type check gate unless using JSDoc (skipped for now)
    return GateResult.builder()
        .gate(ValidationGate.TYPE_CHECK)
        .passed(true)
        .duration(Duration.ZERO)
        .errors(Collections.emptyList())
        .rawOutput("JavaScript type check skipped")
        .build();
  }

  @Override
  public boolean isAvailable() {
    ProcessResult r =
        processExecutor.execute(
            ProcessCommand.builder()
                .args(List.of("node", "--version"))
                .workingDir(Path.of(System.getProperty("user.dir")))
                .timeout(Duration.ofSeconds(5))
                .build());
    return r.isSuccess();
  }
}
