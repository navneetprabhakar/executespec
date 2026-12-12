package com.navneet.executespec.tool;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ShellCommandConfinementPathTest {
  @Test
  void acceptsNormalizedWorkspaceAndToolchainPaths() {
    assertThat(
            ShellCommandConfinement.rejectUnconfinedAbsolutePath(
                new String[] {"cat", "/synthetic/run/src/../README.md"}, "/synthetic/run"))
        .isNull();
    assertThat(
            ShellCommandConfinement.rejectUnconfinedAbsolutePath(
                new String[] {"cat", "/usr/share/java/config"}, "/synthetic/run"))
        .isNull();
  }

  @Test
  void requiresDirectorySegmentsAndExactDeviceNames() {
    for (String path :
        new String[] {"/application/readme", "/workspace-other/readme", "/dev/null-extra"}) {
      assertThat(
              ShellCommandConfinement.rejectUnconfinedAbsolutePath(
                  new String[] {"cat", path}, "/synthetic/run"))
          .isNotNull();
    }
    assertThat(
            ShellCommandConfinement.rejectUnconfinedAbsolutePath(
                new String[] {"cat", "/dev/null"}, "/synthetic/run"))
        .isNull();
  }

  @Test
  void aFilesystemRootDoesNotAdmitEveryAbsolutePath() {
    assertThat(
            ShellCommandConfinement.rejectUnconfinedAbsolutePath(
                new String[] {"cat", "/synthetic/config"}, "/"))
        .isNotNull();
  }
}
