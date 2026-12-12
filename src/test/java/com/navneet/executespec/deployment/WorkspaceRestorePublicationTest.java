package com.navneet.executespec.deployment;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.file.*;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.zip.*;

import com.navneet.executespec.config.AgentProperties;
import com.navneet.executespec.state.StateStore;
import com.navneet.executespec.state.entity.PipelineRun;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspaceRestorePublicationTest {
  @TempDir Path root;

  @Test
  void concurrentReadersReceiveOnlyTheCompletedWorkspace() throws Exception {
    var props = new AgentProperties();
    props.setWorkspace(root.toString());
    var state = mock(StateStore.class);
    var gcs = mock(GcsWorkspaceStore.class);
    when(state.findRun("run-1"))
        .thenReturn(
            Optional.of(
                PipelineRun.builder().runId("run-1").gcsWorkspaceKey("synthetic/archive").build()));
    Path archive = root.resolve("fixture.zip");
    try (var out = new ZipOutputStream(Files.newOutputStream(archive))) {
      out.putNextEntry(new ZipEntry("README.md"));
      out.write("synthetic workspace".getBytes(java.nio.charset.StandardCharsets.UTF_8));
      out.closeEntry();
    }
    CountDownLatch downloading = new CountDownLatch(1), release = new CountDownLatch(1);
    when(gcs.downloadToTemp("synthetic/archive", "run-1"))
        .thenAnswer(
            ignored -> {
              downloading.countDown();
              if (!release.await(5, TimeUnit.SECONDS))
                throw new IllegalStateException("fixture timed out");
              return archive;
            });
    var service = new WorkspaceRestoreService(props, state, gcs);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var first = pool.submit(() -> service.ensureWorkspaceAvailable("run-1"));
      assertThat(downloading.await(5, TimeUnit.SECONDS)).isTrue();
      var second = pool.submit(() -> service.ensureWorkspaceAvailable("run-1"));
      assertThat(Files.exists(root.resolve("run-1"))).isFalse();
      release.countDown();
      Path restored = first.get(15, TimeUnit.SECONDS);
      assertThat(second.get(15, TimeUnit.SECONDS)).isEqualTo(restored);
      assertThat(Files.readString(restored.resolve("README.md"))).isEqualTo("synthetic workspace");
      assertThat(Files.isDirectory(restored.resolve(".git"))).isTrue();
      verify(gcs, times(1)).downloadToTemp("synthetic/archive", "run-1");
    } finally {
      release.countDown();
    }
  }

  @Test
  void runtimeDownloadFailureLeavesNoCanonicalOrStagingDirectory() throws Exception {
    var props = new AgentProperties();
    props.setWorkspace(root.toString());
    var state = mock(StateStore.class);
    var gcs = mock(GcsWorkspaceStore.class);
    when(state.findRun("run-1"))
        .thenReturn(
            Optional.of(
                PipelineRun.builder().runId("run-1").gcsWorkspaceKey("synthetic/archive").build()));
    when(gcs.downloadToTemp("synthetic/archive", "run-1"))
        .thenThrow(new IllegalStateException("synthetic unavailable archive"));
    var service = new WorkspaceRestoreService(props, state, gcs);
    assertThatThrownBy(() -> service.ensureWorkspaceAvailable("run-1"))
        .isInstanceOf(IllegalStateException.class);
    assertThat(root.toFile().list()).isEmpty();
  }
}
