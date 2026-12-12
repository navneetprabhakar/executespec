package com.navneet.executespec.context;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

import com.navneet.executespec.security.SafeWorkspacePath;

/** Guarded, bounded artifact IO; live workspace authority remains the caller's responsibility. */
final class WorkspaceArtifactStore {
  private WorkspaceArtifactStore() {}

  static String read(Path workspace, Path source, int maxBytes) throws IOException {
    if (maxBytes < 0 || maxBytes == Integer.MAX_VALUE)
      throw new IllegalArgumentException("Invalid read bound");
    SafeWorkspacePath.requireWithin(workspace, source);
    if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS))
      throw new IOException("Artifact is not a regular file");
    try (var input = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS)) {
      byte[] bytes = input.readNBytes(maxBytes + 1);
      if (bytes.length > maxBytes) throw new IOException("Artifact exceeds read bound");
      return new String(bytes, StandardCharsets.UTF_8);
    }
  }

  static void replace(Path workspace, Path target, String content, int maxBytes)
      throws IOException {
    byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
    if (bytes.length > maxBytes) throw new IOException("Artifact exceeds write bound");
    SafeWorkspacePath.requireWithin(workspace, target);
    Files.createDirectories(target.getParent());
    SafeWorkspacePath.requireWithin(workspace, target);
    Path temporary = target.resolveSibling(".artifact-" + UUID.randomUUID() + ".tmp");
    SafeWorkspacePath.requireWithin(workspace, temporary);
    boolean owned = false;
    try {
      try (var output =
          Files.newOutputStream(
              temporary,
              StandardOpenOption.CREATE_NEW,
              StandardOpenOption.WRITE,
              LinkOption.NOFOLLOW_LINKS)) {
        owned = true;
        output.write(bytes);
      }
      SafeWorkspacePath.requireWithin(workspace, temporary);
      SafeWorkspacePath.requireWithin(workspace, target);
      Files.move(
          temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } finally {
      if (owned) {
        SafeWorkspacePath.requireWithin(workspace, temporary);
        Files.deleteIfExists(temporary);
      }
    }
  }
}
