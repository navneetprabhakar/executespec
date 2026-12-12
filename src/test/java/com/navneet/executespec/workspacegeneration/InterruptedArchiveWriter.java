package com.navneet.executespec.workspacegeneration;

import java.nio.file.Files;
import java.nio.file.Path;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.navneet.executespec.deployment.LocalGenerationCheckpointStore;
import com.navneet.executespec.integration.CorrectionWorkspaceTransaction;

import org.apache.commons.codec.digest.DigestUtils;

/** Standalone local writer. Exits after physical persistence, before publishing a step receipt. */
public final class InterruptedArchiveWriter {
  private InterruptedArchiveWriter() {}

  public static void main(String[] args) throws Exception {
    var workspaces = new CorrectionWorkspaceTransaction();
    var checkpoint = workspaces.begin(Path.of(args[0]).resolve(args[1]));
    var archive =
        new WorkspaceGenerationArchiveService(new ObjectMapper(), workspaces).create(checkpoint);
    String digest;
    try (var in = Files.newInputStream(archive)) {
      digest = DigestUtils.sha256Hex(in);
    }
    new LocalGenerationCheckpointStore(args[0])
        .store(args[1], checkpoint.generation(), digest, archive);
    Files.writeString(Path.of(args[0]).resolve(args[1] + ".digest"), digest);
  }
}
