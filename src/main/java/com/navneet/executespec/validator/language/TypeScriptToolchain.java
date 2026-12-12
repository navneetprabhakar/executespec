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
import com.navneet.executespec.validator.execution.TscOutputParser;
import com.navneet.executespec.validator.model.GateResult;
import com.navneet.executespec.validator.model.Language;
import com.navneet.executespec.validator.model.ValidationError;
import com.navneet.executespec.validator.model.ValidationGate;

import org.springframework.stereotype.Component;

@Component
public class TypeScriptToolchain extends AbstractNodeToolchain {

  private final TscOutputParser tscOutputParser;

  public TypeScriptToolchain(
      ProcessExecutor executor,
      TscOutputParser tscOutputParser,
      EslintOutputParser eslint,
      GenericTestOutputParser tests) {
    super(executor, eslint, tests);
    this.tscOutputParser = tscOutputParser;
  }

  @Override
  protected TestFile testFile(String name) {
    return new TestFile(
        name.replaceFirst("\\.(ts|tsx)$", ""), name.endsWith(".tsx") ? "tsx" : "ts");
  }

  @Override
  public Language getLanguage() {
    return Language.TYPESCRIPT;
  }

  @Override
  public GateResult syntaxCheck(Path projectRoot, Path filePath, Duration timeout) {
    return GateResult.builder()
        .gate(ValidationGate.SYNTAX)
        .passed(true)
        .duration(Duration.ZERO)
        .errors(Collections.emptyList())
        .rawOutput("TypeScript syntax check delegated to tsc --noEmit in type check")
        .build();
  }

  @Override
  public GateResult typeCheck(Path projectRoot, Path filePath, Duration timeout) {
    if (!Files.exists(projectRoot.resolve("tsconfig.json"))) {
      return GateResult.unmeasured(ValidationGate.TYPE_CHECK, "No tsconfig.json found");
    }

    ProcessResult result =
        processExecutor.execute(
            ProcessCommand.builder()
                .args(List.of("npx", "tsc", "--noEmit", "--pretty", "false"))
                .workingDir(projectRoot)
                .timeout(timeout)
                .build());

    List<ValidationError> errors =
        result.isSuccess() ? Collections.emptyList() : tscOutputParser.parse(result.getOutput());

    return GateResult.builder()
        .gate(ValidationGate.TYPE_CHECK)
        .passed(result.isSuccess())
        .duration(result.getDuration())
        .errors(errors)
        .rawOutput(result.getOutput())
        .build();
  }

  @Override
  public boolean isAvailable() {
    // Check that npx is available — tsc will be resolved from each project's node_modules at
    // validation time
    ProcessResult r =
        processExecutor.execute(
            ProcessCommand.builder()
                .args(List.of("npx", "--version"))
                .workingDir(Path.of(System.getProperty("user.dir")))
                .timeout(Duration.ofSeconds(5))
                .build());
    return r.isSuccess();
  }
}
