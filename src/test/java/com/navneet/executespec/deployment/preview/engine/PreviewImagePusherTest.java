package com.navneet.executespec.deployment.preview.engine;

import static org.assertj.core.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PreviewImagePusherTest {
  @Test
  void hiddenInputsAndToolchainChangeFingerprint(@TempDir Path root) throws Exception {
    Files.writeString(root.resolve("Dockerfile"), "FROM scratch");
    var first = PreviewImagePusher.workspaceSha(root, "1");
    Files.writeString(root.resolve(".dockerignore"), "target");
    assertThat(PreviewImagePusher.workspaceSha(root, "1")).isNotEqualTo(first);
    assertThat(PreviewImagePusher.workspaceSha(root, "2"))
        .isNotEqualTo(PreviewImagePusher.workspaceSha(root, "1"));
    Files.createSymbolicLink(root.resolve("alias"), Path.of("Dockerfile"));
    assertThatThrownBy(() -> PreviewImagePusher.workspaceSha(root, "2"))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void receiptMustIdentifyOneDigest() {
    var digest = "sha256:" + "f".repeat(64);
    String receipt = "tag: digest: " + digest + " size: 789";
    assertThat(PreviewImagePusher.digest(receipt)).isEqualTo(digest);
    assertThatThrownBy(() -> PreviewImagePusher.digest(receipt + "\n" + receipt))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> PreviewImagePusher.digest("tag exists"))
        .isInstanceOf(IllegalStateException.class);
  }
}
