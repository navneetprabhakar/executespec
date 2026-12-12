package com.navneet.executespec.deployment;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.zip.ZipOutputStream;

import com.navneet.executespec.security.ArtifactPublicationGuard;

import org.junit.jupiter.api.Test;

class WorkspaceGeneratedExportTest {
  final ArtifactPublicationGuard guard = mock(ArtifactPublicationGuard.class);
  final WorkspaceExportService service =
      new WorkspaceExportService(null, null, null, null, null, guard, null, null, null, null);

  @Test
  void everyGeneratedEntryPassesThePublicationGuard() throws Exception {
    try (var zip = new ZipOutputStream(new ByteArrayOutputStream())) {
      var budget = new WorkspaceExportService.ExportBudget(100, 4);
      for (String name : new String[] {"README.md", "Dockerfile", ".gitignore", ".dockerignore"}) {
        service.writeGeneratedEntry(zip, budget, name, "synthetic text");
        verify(guard).assertContentSafe(eq(name), any(byte[].class));
      }
    }
  }

  @Test
  void publicationRefusalPropagatesBeforeTheEntryIsWritten() throws Exception {
    doThrow(new IOException("synthetic publication refusal"))
        .when(guard)
        .assertContentSafe(anyString(), any());
    var zip = mock(ZipOutputStream.class);
    assertThatThrownBy(
            () ->
                service.writeGeneratedEntry(
                    zip,
                    new WorkspaceExportService.ExportBudget(100, 4),
                    "Dockerfile",
                    "synthetic"))
        .isInstanceOf(IOException.class);
    verifyNoInteractions(zip);
  }

  @Test
  void generatedAndWorkspaceEntriesShareOneQuota() throws Exception {
    try (var zip = new ZipOutputStream(new ByteArrayOutputStream())) {
      var budget = new WorkspaceExportService.ExportBudget(5, 3);
      service.writeGeneratedEntry(zip, budget, "README.md", "abc");
      assertThatThrownBy(() -> service.writeGeneratedEntry(zip, budget, ".gitignore", "def"))
          .isInstanceOf(WorkspaceExportService.ExportTooLargeException.class);
    }
  }
}
