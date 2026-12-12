package com.navneet.executespec.context;

import static org.assertj.core.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspaceArtifactStoreTest {
  @TempDir Path workspace;

  @Test
  void replacesCompleteArtifactAndRemovesOwnedTemporaryFiles() throws Exception {
    Path target = workspace.resolve(".agent-context/snapshot.json");
    WorkspaceArtifactStore.replace(workspace, target, "first", 32);
    WorkspaceArtifactStore.replace(workspace, target, "second", 32);
    assertThat(WorkspaceArtifactStore.read(workspace, target, 32)).isEqualTo("second");
    try (var files = Files.list(target.getParent())) {
      assertThat(files.toList()).containsExactly(target);
    }
  }

  @Test
  void byteBoundsPreservePreviousArtifactOnRejectedReplacement() throws Exception {
    Path target = workspace.resolve("snapshot.json");
    WorkspaceArtifactStore.replace(workspace, target, "old", 3);
    assertThatThrownBy(() -> WorkspaceArtifactStore.replace(workspace, target, "new content", 3))
        .isInstanceOf(java.io.IOException.class);
    assertThat(WorkspaceArtifactStore.read(workspace, target, 3)).isEqualTo("old");
    assertThatThrownBy(() -> WorkspaceArtifactStore.read(workspace, target, 2))
        .isInstanceOf(java.io.IOException.class);
  }
}
