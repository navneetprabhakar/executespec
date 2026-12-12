package com.navneet.executespec.deployment;

import java.io.IOException;
import java.time.Duration;

import com.navneet.executespec.testgen.BoundedProcess;

/** Shared deadline/capture adapter for gcloud, preserving JSON stdout independently of stderr. */
final class CloudRunProcess {
  private CloudRunProcess() {}

  record GcloudResult(boolean finished, int exitCode, String stdout, String stderr) {}

  static BoundedProcess.Outcome runBounded(ProcessBuilder pb, Duration timeout) throws IOException {
    try {
      return BoundedProcess.run(pb, timeout);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IOException("Cloud command interrupted", interrupted);
    }
  }

  static GcloudResult runGcloudSeparate(ProcessBuilder pb, Duration timeout)
      throws IOException, InterruptedException {
    var result = BoundedProcess.runSeparate(pb, timeout);
    if (result.stdoutTruncated())
      throw new IOException("Cloud command stdout exceeded capture limit");
    return new GcloudResult(
        result.finished(), result.exitCode(), result.stdout().trim(), result.stderr().trim());
  }
}
