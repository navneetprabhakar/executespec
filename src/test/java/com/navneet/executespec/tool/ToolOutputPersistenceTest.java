package com.navneet.executespec.tool;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ToolOutputPersistenceTest {
  @TempDir Path workspace;

  @Test
  void spillsRemainDistinctAndReadableInsideWorkspace() throws Exception {
    var context = new ExecutionContext("run-1", "task-1", workspace);
    String first = ToolOutput.persistFull(context, "runTests", "first result");
    String second = ToolOutput.persistFull(context, "runTests", "second result");
    assertThat(first).isNotEqualTo(second);
    assertThat(Files.readString(workspace.resolve(first))).isEqualTo("first result");
    assertThat(Files.readString(workspace.resolve(second))).isEqualTo("second result");
  }

  @Test
  void invalidToolIdentifiersDoNotCreateArtifacts() throws Exception {
    var context = new ExecutionContext("run-1", "task-1", workspace);
    for (String tool : new String[] {"", "two words", "path/name", "."}) {
      assertThat(ToolOutput.persistFull(context, tool, "synthetic output")).isNull();
    }
    try (var files = Files.list(workspace)) {
      assertThat(files).isEmpty();
    }
  }
}
