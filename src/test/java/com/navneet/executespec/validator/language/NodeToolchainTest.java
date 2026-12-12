package com.navneet.executespec.validator.language;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import com.navneet.executespec.validator.execution.*;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

class NodeToolchainTest {
  @ParameterizedTest
  @CsvSource({"js,js,jest", "mjs,js,vitest", "cjs,js,jest", "tsx,tsx,vitest", "ts,ts,jest"})
  void resolvesSiblingAndPreservesUnmeasuredGates(
      String source, String suffix, String runner, @TempDir Path root) throws Exception {
    var exec = mock(ProcessExecutor.class);
    var lint = mock(EslintOutputParser.class);
    var tests = mock(GenericTestOutputParser.class);
    LanguageToolchain tool =
        source.startsWith("ts")
            ? new TypeScriptToolchain(exec, mock(TscOutputParser.class), lint, tests)
            : new JavascriptToolchain(exec, lint, tests);
    var file = Path.of("src/App." + source);
    var timeout = Duration.ofSeconds(7);
    assertThat(tool.lintCheck(root, file, timeout).isMeasured()).isFalse();
    assertThat(tool.unitTest(root, file, timeout).isMeasured()).isFalse();
    verifyNoInteractions(exec);
    Files.createDirectory(root.resolve("src"));
    Files.createFile(root.resolve("src/App.spec." + suffix));
    Files.createFile(root.resolve("eslint.config.mjs"));
    if (runner.equals("vitest")) Files.createFile(root.resolve("vitest.config.ts"));
    when(exec.execute(any()))
        .thenReturn(
            ProcessExecutor.ProcessResult.builder()
                .exitCode(0)
                .duration(timeout)
                .output("ok")
                .build());
    assertThat(tool.lintCheck(root, file, timeout).isPassed()).isTrue();
    assertThat(tool.unitTest(root, file, timeout).isPassed()).isTrue();
    Files.createFile(root.resolve("src/App.test." + suffix));
    assertThat(tool.unitTest(root, file, timeout).isPassed()).isTrue();
    var captured = ArgumentCaptor.forClass(ProcessExecutor.ProcessCommand.class);
    verify(exec, times(3)).execute(captured.capture());
    var commands = captured.getAllValues();
    assertThat(commands)
        .allMatch(c -> root.equals(c.getWorkingDir()) && timeout.equals(c.getTimeout()));
    assertThat(commands.get(0).getArgs())
        .containsExactly("npx", "eslint", "--format", "compact", root.resolve(file).toString());
    assertThat(commands.get(1).getArgs())
        .containsExactly("npx", runner, "--run", "src/App.spec." + suffix);
    assertThat(commands.get(2).getArgs())
        .containsExactly("npx", runner, "--run", "src/App.test." + suffix);
  }
}
