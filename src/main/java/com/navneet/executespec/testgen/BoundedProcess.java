package com.navneet.executespec.testgen;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import io.micrometer.context.ContextSnapshotFactory;
import lombok.extern.slf4j.Slf4j;

/** Concurrent bounded capture with one deadline for process exit and stream completion. */
@Slf4j
public final class BoundedProcess {
  private static final int MAX_OUTPUT_CHARS = 1_000_000;
  private static final ContextSnapshotFactory CONTEXT = ContextSnapshotFactory.builder().build();

  private BoundedProcess() {}

  /** Compatibility entry point; callers select merged stderr on the builder. */
  public static Outcome run(ProcessBuilder builder, Duration timeout)
      throws IOException, InterruptedException {
    var result = runSeparate(builder, timeout);
    return new Outcome(result.finished(), result.exitCode(), result.stdout());
  }

  /** Keeps the end of combined logs without allocating complete lines. */
  public static Outcome runTail(ProcessBuilder builder, Duration timeout, int limit)
      throws IOException, InterruptedException {
    validate(timeout, limit);
    var result = collect(builder.start(), timeout, limit, true);
    return new Outcome(result.finished(), result.exitCode(), result.stdout());
  }

  public static SeparateOutcome runSeparate(ProcessBuilder builder, Duration timeout)
      throws IOException, InterruptedException {
    validate(timeout, MAX_OUTPUT_CHARS);
    return collect(builder.start(), timeout, MAX_OUTPUT_CHARS, false);
  }

  private static void validate(Duration timeout, int limit) throws InterruptedException {
    if (Thread.currentThread().isInterrupted())
      throw new InterruptedException("Process cancelled before launch");
    if (timeout == null || timeout.isNegative() || timeout.isZero() || limit <= 0)
      throw new IllegalArgumentException("Positive process timeout and output limit required");
  }

  // Package-visible for deterministic lifecycle tests without launching external commands.
  static SeparateOutcome collect(Process process, Duration timeout, int limit, boolean tail)
      throws InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();
    Capture out = new Capture(process.getInputStream(), limit, tail);
    Capture err = new Capture(process.getErrorStream(), limit, tail);
    Thread outDrain =
        Thread.ofVirtual().name("bounded-process-out").start(CONTEXT.captureAll().wrap(out));
    Thread errDrain =
        Thread.ofVirtual().name("bounded-process-err").start(CONTEXT.captureAll().wrap(err));
    boolean complete = false;
    try {
      boolean exited =
          process.waitFor(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
      if (exited) {
        joinUntil(outDrain, deadline);
        joinUntil(errDrain, deadline);
      }
      complete = exited && !outDrain.isAlive() && !errDrain.isAlive() && !out.failed && !err.failed;
      return new SeparateOutcome(
          complete,
          complete ? process.exitValue() : -1,
          out.snapshot(),
          err.snapshot(),
          out.truncated(),
          err.truncated());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw interrupted;
    } finally {
      if (!complete) {
        destroyTree(process);
        outDrain.interrupt();
        errDrain.interrupt();
        // Stream close can block behind an OS read; cleanup must not block the deadline owner.
        Thread.ofVirtual()
            .name("bounded-process-stream-cleanup")
            .start(
                CONTEXT
                    .captureAll()
                    .wrap(
                        () -> {
                          close(process.getInputStream());
                          close(process.getErrorStream());
                          try {
                            process.getOutputStream().close();
                          } catch (IOException ignored) {
                            log.debug("Process stdin already closed");
                          }
                        }));
      }
    }
  }

  private static void joinUntil(Thread thread, long deadline) throws InterruptedException {
    long remaining = deadline - System.nanoTime();
    if (remaining > 0) thread.join(Duration.ofNanos(remaining));
  }

  private static void close(InputStream stream) {
    try {
      stream.close();
    } catch (IOException failure) {
      log.debug("Process stream close failed: {}", failure.getMessage());
    }
  }

  private static void destroyTree(Process process) {
    // Direct-child termination must not wait for potentially blocked OS process-table discovery.
    Thread.ofVirtual()
        .name("bounded-process-descendant-cleanup")
        .start(
            CONTEXT
                .captureAll()
                .wrap(
                    () -> {
                      try {
                        process.descendants().forEach(ProcessHandle::destroyForcibly);
                      } catch (RuntimeException failure) {
                        log.debug(
                            "Process descendant cleanup unavailable: {}", failure.getMessage());
                      }
                    }));
    process.destroyForcibly();
  }

  private static final class Capture implements Runnable {
    private final InputStream stream;
    private final int limit;
    private final boolean tail;
    private final StringBuilder text = new StringBuilder();
    private boolean truncated;
    private volatile boolean failed;

    Capture(InputStream stream, int limit, boolean tail) {
      this.stream = stream;
      this.limit = limit;
      this.tail = tail;
    }

    @Override
    public void run() {
      try (var reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
        char[] buffer = new char[4096];
        int count;
        while ((count = reader.read(buffer)) != -1) append(buffer, count);
      } catch (IOException failure) {
        failed = true;
        log.debug("Process output drain failed: {}", failure.getMessage());
      }
    }

    private synchronized void append(char[] buffer, int count) {
      truncated |= count > limit - text.length();
      if (tail) {
        int retained = Math.min(count, limit);
        int remove = Math.max(0, text.length() + retained - limit);
        if (remove > 0) text.delete(0, remove);
        text.append(buffer, count - retained, retained);
      } else {
        text.append(buffer, 0, Math.min(count, limit - text.length()));
      }
    }

    synchronized String snapshot() {
      return text.toString();
    }

    synchronized boolean truncated() {
      return truncated;
    }
  }

  public record Outcome(boolean finished, int exitCode, String output) {}

  public record SeparateOutcome(
      boolean finished,
      int exitCode,
      String stdout,
      String stderr,
      boolean stdoutTruncated,
      boolean stderrTruncated) {}
}
