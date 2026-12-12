package com.navneet.executespec.testgen;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

/** Small synthetic process objects exercise lifecycle/capture without invoking cloud tooling. */
class BoundedProcessLifecycleTest {
  private Process process(String out, String err) throws Exception {
    var process = mock(Process.class);
    when(process.getInputStream())
        .thenReturn(new ByteArrayInputStream(out.getBytes(StandardCharsets.UTF_8)));
    when(process.getErrorStream())
        .thenReturn(new ByteArrayInputStream(err.getBytes(StandardCharsets.UTF_8)));
    when(process.getOutputStream()).thenReturn(OutputStream.nullOutputStream());
    when(process.waitFor(anyLong(), any(TimeUnit.class))).thenReturn(true);
    when(process.exitValue()).thenReturn(0);
    when(process.descendants()).thenReturn(Stream.empty());
    return process;
  }

  @Test
  void capsChunksWithoutLineAllocationAndKeepsStreamsSeparate() throws Exception {
    var result =
        BoundedProcess.collect(process("abcdefghijkl", "warning"), Duration.ofSeconds(2), 8, false);
    assertThat(result.finished()).isTrue();
    assertThat(result.stdout()).isEqualTo("abcdefgh");
    assertThat(result.stderr()).isEqualTo("warning");
    assertThat(result.stdoutTruncated()).isTrue();
    assertThat(result.stderrTruncated()).isFalse();
  }

  @Test
  void tailCapturePreservesTheFinalDiagnostic() throws Exception {
    var result =
        BoundedProcess.collect(process("abcdefghijkl", ""), Duration.ofSeconds(2), 8, true);
    assertThat(result.stdout()).isEqualTo("efghijkl");
    assertThat(result.stdoutTruncated()).isTrue();
  }

  @Test
  void timeoutDestroysTheOwnedProcessAndCannotReportSuccess() throws Exception {
    var process = process("started", "");
    when(process.waitFor(anyLong(), any(TimeUnit.class))).thenReturn(false);
    var result = BoundedProcess.collect(process, Duration.ofSeconds(2), 8, false);
    assertThat(result.finished()).isFalse();
    assertThat(result.exitCode()).isEqualTo(-1);
    verify(process).destroyForcibly();
  }

  @Test
  void interruptionCleansUpAndPropagatesCancellation() throws Exception {
    var process = process("", "");
    when(process.waitFor(anyLong(), any(TimeUnit.class)))
        .thenThrow(new InterruptedException("synthetic cancellation"));
    try {
      assertThatThrownBy(() -> BoundedProcess.collect(process, Duration.ofSeconds(2), 8, false))
          .isInstanceOf(InterruptedException.class);
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
      verify(process).destroyForcibly();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void failedDrainCannotMasqueradeAsSuccessfulCompletion() throws Exception {
    var process = process("", "");
    when(process.getInputStream())
        .thenReturn(
            new InputStream() {
              @Override
              public int read() throws IOException {
                throw new IOException("synthetic read failure");
              }
            });
    var result = BoundedProcess.collect(process, Duration.ofSeconds(2), 8, false);
    assertThat(result.finished()).isFalse();
    verify(process).destroyForcibly();
  }
}
