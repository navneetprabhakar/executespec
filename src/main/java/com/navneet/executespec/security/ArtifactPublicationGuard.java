package com.navneet.executespec.security;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import com.navneet.executespec.config.AgentProperties;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Repository;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

/**
 * Final fail-closed gate for artifacts that are about to leave an ExecuteSpec workspace.
 *
 * <p>Write/edit tools remain useful early feedback, but are not a security boundary: shell and
 * local-hands clients can create files without those tools, and a repository can already contain a
 * credential. Publication therefore scans the complete Git candidate set or every archive member
 * immediately before push/download. Findings expose only category and relative path, never the
 * matched value. There is deliberately no silent or caller-controlled bypass.
 */
@Component
@RequiredArgsConstructor
public class ArtifactPublicationGuard {

  private static final int MAX_GIT_PATH_BYTES = 32 * 1024 * 1024;
  private static final int MAX_ARCHIVE_ENTRIES = 100_000;
  private static final long MAX_ARCHIVE_ENTRY_BYTES = 512L * 1024 * 1024;
  private static final long MAX_ARCHIVE_TOTAL_BYTES = 2L * 1024 * 1024 * 1024;
  private static final long GIT_ENUMERATION_TIMEOUT_SECONDS = 15;

  /**
   * RR-084 — wall-clock ceiling for a single synchronous archive scan. The per-entry / per-member /
   * total-inflated byte caps still apply, but a crafted archive (deep compression, many members)
   * can monopolize a request or background worker for a long time before it reaches any nominal
   * byte limit. This deadline bounds the total time the byte-by-byte / regex-streaming scan may run
   * and fails closed when exceeded, so a single publication cannot pin a worker indefinitely.
   * Smaller product byte limits, compressed-size/ratio budgets, cancellable isolated scanning and
   * an asynchronous status channel for large governed exports remain a deeper follow-up.
   */
  private static final long MAX_ARCHIVE_SCAN_MILLIS = 120_000;

  private final AgentProperties properties;
  private final GeneratedSecretScanner scanner;

  public void assertGitWorkspaceSafe(String runId) throws IOException {
    assertGitWorkspaceSafe(runId, null);
  }

  public void assertGitWorkspaceSafe(String runId, String subPath) throws IOException {
    Path runRoot = Path.of(properties.getWorkspace(), runId).toAbsolutePath().normalize();
    Path repoRoot =
        subPath == null || subPath.isBlank() ? runRoot : runRoot.resolve(subPath).normalize();
    if (!repoRoot.startsWith(runRoot) || !Files.isDirectory(repoRoot)) {
      throw new PublicationBlockedException("INVALID_WORKSPACE", "(invalid workspace)");
    }

    Path candidateList = Files.createTempFile("executespec-publication-candidates-", ".bin");
    try {
      List<GitCandidate> candidates = new ArrayList<>();
      long candidateBytes = 0;
      for (boolean tracked : new boolean[] {true, false}) {
        List<String> command =
            new ArrayList<>(List.of("git", "-C", repoRoot.toString(), "ls-files", "-z"));
        command.addAll(
            tracked ? List.of("--stage", "--cached") : List.of("--others", "--exclude-standard"));
        Process process =
            new ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(candidateList.toFile())
                .start();
        try {
          if (!process.waitFor(GIT_ENUMERATION_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            throw new PublicationBlockedException(
                "GIT_CANDIDATE_ENUMERATION_TIMEOUT", "(repository)");
          }
          if (process.exitValue() != 0) {
            throw new PublicationBlockedException(
                "GIT_CANDIDATE_ENUMERATION_FAILED", "(repository)");
          }
          candidateBytes += Files.size(candidateList);
          if (candidateBytes > MAX_GIT_PATH_BYTES) {
            throw new PublicationBlockedException("CANDIDATE_LIST_TOO_LARGE", "(repository)");
          }
          for (byte[] record : nulSeparated(Files.readAllBytes(candidateList))) {
            candidates.add(parseGitCandidate(record, tracked));
          }
        } finally {
          if (process.isAlive()) process.destroyForcibly();
        }
      }
      try (GitBlobReader blobs = new GitBlobReader(repoRoot)) {
        for (GitCandidate candidate : candidates) {
          assertLabelSafe(candidate.label());
          if (candidate.gitlink()) {
            // A gitlink publishes only its path/metadata; the submodule checkout is not our tree.
            continue;
          }
          if (candidate.objectId() != null) {
            // RR-080 — the INDEXED blob is what an outgoing commit carries. Scanning the worktree
            // file alone let a secret be staged and then overwritten or deleted on disk.
            blobs.scan(candidate.objectId(), candidate.label(), this::assertStreamSafe);
          } else if (!candidate.pathDecodable()) {
            // RR-081 — an untracked entry whose raw Git bytes are not valid UTF-8 cannot be
            // resolved to a filesystem path we can prove we scanned. Fail closed.
            throw new PublicationBlockedException(
                "UNDECODABLE_GIT_PATH", "(undecodable artifact path)");
          }
          // Tracked entries are additionally scanned on disk: if the caller stages after this gate,
          // the worktree copy is what becomes the commit. Untracked entries only exist on disk.
          if (candidate.objectId() == null
              && !Files.exists(
                  repoRoot.resolve(candidate.relativePath()), LinkOption.NOFOLLOW_LINKS)) {
            throw new PublicationBlockedException("MISSING_GIT_CANDIDATE", candidate.label());
          }
          assertRepositoryPathSafe(repoRoot, candidate.relativePath());
        }
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted while checking publication candidates", interrupted);
    } finally {
      Files.deleteIfExists(candidateList);
    }
  }

  /** Read only the immutable tree named by the prepared receipt, independent of HEAD and index. */
  public void assertPreparedCommitSafe(String runId, String subPath, String commitId, String treeId)
      throws IOException {
    Path root = Path.of(properties.getWorkspace(), runId).toAbsolutePath().normalize();
    Path repo = root.resolve(subPath).normalize();
    if (!repo.startsWith(root) || !repo.toRealPath().startsWith(root.toRealPath()))
      throw new PublicationBlockedException("INVALID_WORKSPACE", "(repository)");
    try (var git = Git.open(repo.toFile())) {
      assertCommitSafe(git.getRepository(), commitId, treeId);
    }
  }

  public void assertCommitSafe(Repository repository, String commitId, String treeId)
      throws IOException {
    GitCommitTreeReader.scan(
        repository, commitId, treeId, MAX_GIT_PATH_BYTES, scanDeadline(), this::assertStreamSafe);
  }

  public void assertFileSafe(Path root, Path file) throws IOException {
    Path normalizedRoot = root.toAbsolutePath().normalize();
    Path normalized = file.toAbsolutePath().normalize();
    if (!normalized.startsWith(normalizedRoot)) {
      throw new PublicationBlockedException("PATH_ESCAPE", "(outside workspace)");
    }
    scanPath(normalizedRoot, normalized, normalizedRoot.relativize(normalized).toString());
  }

  public void assertZipSafe(Path archive) throws IOException {
    assertZipSafe(archive, MAX_ARCHIVE_ENTRIES, MAX_ARCHIVE_ENTRY_BYTES, MAX_ARCHIVE_TOTAL_BYTES);
  }

  void assertZipSafe(Path archive, int maxEntries, long maxEntryBytes, long maxTotalBytes)
      throws IOException {
    int entries = 0;
    long[] totalBytes = {0L};
    long deadline = scanDeadline();
    try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(archive))) {
      ZipEntry entry;
      while ((entry = zip.getNextEntry()) != null) {
        assertScanWithinBudget(deadline);
        entries++;
        if (entries > maxEntries) {
          throw new PublicationBlockedException("ARCHIVE_ENTRY_LIMIT_EXCEEDED", "(archive)");
        }
        assertArchiveEntryNameSafe(entry.getName());
        assertLabelSafe(entry.getName());
        var bounded =
            new BoundedArchiveEntryInputStream(
                zip, entry.getName(), totalBytes, maxEntryBytes, maxTotalBytes, deadline);
        if (entry.isDirectory()) {
          if (bounded.read() != -1) {
            throw new PublicationBlockedException(
                "NONEMPTY_ARCHIVE_DIRECTORY", safePath(entry.getName()));
          }
        } else {
          assertStreamSafe(entry.getName(), bounded);
        }
        zip.closeEntry();
      }
    }
  }

  public void assertContentSafe(String label, byte[] content) throws IOException {
    assertStreamSafe(label, new ByteArrayInputStream(content == null ? new byte[0] : content));
  }

  /** Validates the bounded USTAR+gzip format used by governed project exports. */
  public void assertTarGzipSafe(Path archive) throws IOException {
    int entries = 0;
    long totalBytes = 0;
    long deadline = scanDeadline();
    try (InputStream file = Files.newInputStream(archive);
        GZIPInputStream gzip = new GZIPInputStream(file)) {
      byte[] header = new byte[512];
      while (true) {
        assertScanWithinBudget(deadline);
        UstarTarReader.readFully(gzip, header);
        if (UstarTarReader.allZero(header)) return;
        UstarTarReader.validateTarHeader(header);
        entries++;
        if (entries > MAX_ARCHIVE_ENTRIES) {
          throw new PublicationBlockedException("ARCHIVE_ENTRY_LIMIT_EXCEEDED", "(archive)");
        }
        String name = UstarTarReader.tarName(header);
        assertArchiveEntryNameSafe(name);
        assertLabelSafe(name);
        long size = UstarTarReader.parseTarOctal(header, 124, 12);
        if (size > MAX_ARCHIVE_ENTRY_BYTES) {
          throw new PublicationBlockedException("ARCHIVE_MEMBER_TOO_LARGE", safePath(name));
        }
        if (totalBytes > MAX_ARCHIVE_TOTAL_BYTES - size) {
          throw new PublicationBlockedException(
              "ARCHIVE_INFLATED_SIZE_LIMIT_EXCEEDED", "(archive)");
        }
        totalBytes += size;
        byte type = header[156];
        if (type == 0 || type == '0') {
          assertStreamSafe(name, new FixedLengthInputStream(gzip, size));
        } else if (type == '5' && size == 0) {
          // Directory metadata only.
        } else {
          throw new PublicationBlockedException("UNSUPPORTED_TAR_ENTRY_TYPE", "(archive member)");
        }
        UstarTarReader.skipFully(gzip, (512 - (size % 512)) % 512);
      }
    }
  }

  private void assertRepositoryPathSafe(Path root, String relative) throws IOException {
    if (relative == null || relative.isBlank()) return;
    assertLabelSafe(relative);
    Path candidate = root.resolve(relative).normalize();
    if (!candidate.startsWith(root)) {
      throw new PublicationBlockedException("PATH_ESCAPE", "(escaped repository path)");
    }
    // Deleted tracked files appear in ls-files but are not part of the outgoing tree.
    if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) return;
    scanPath(root, candidate, relative);
  }

  private void assertArchiveEntryNameSafe(String name) throws IOException {
    if (name == null || name.isBlank()) {
      throw new PublicationBlockedException("INVALID_ARCHIVE_PATH", "(archive member)");
    }
    String normalized = name.replace('\\', '/');
    if (normalized.startsWith("/")
        || normalized.matches("^[A-Za-z]:/.*")
        || normalized.indexOf('\0') >= 0) {
      throw new PublicationBlockedException("ARCHIVE_PATH_TRAVERSAL", "(archive member)");
    }
    for (String segment : normalized.split("/", -1)) {
      if ("..".equals(segment)) {
        throw new PublicationBlockedException("ARCHIVE_PATH_TRAVERSAL", "(archive member)");
      }
    }
  }

  private void scanPath(Path root, Path candidate, String relative) throws IOException {
    assertLabelSafe(relative);
    if (Files.isSymbolicLink(candidate)) {
      assertContentSafe(
          relative, Files.readSymbolicLink(candidate).toString().getBytes(StandardCharsets.UTF_8));
      return;
    }
    if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
      throw new PublicationBlockedException("UNSUPPORTED_FILE_TYPE", safePath(relative));
    }
    try (InputStream input = Files.newInputStream(candidate)) {
      assertStreamSafe(root.relativize(candidate).toString(), input);
    }
  }

  private void assertStreamSafe(String relative, InputStream input) throws IOException {
    assertLabelSafe(relative);
    Optional<GeneratedSecretScanner.Finding> finding = scanner.scan(input);
    if (finding.isPresent()) {
      throw new PublicationBlockedException(finding.orElseThrow().category(), safePath(relative));
    }
  }

  private void assertLabelSafe(String label) throws IOException {
    Optional<GeneratedSecretScanner.Finding> finding = scanner.scan(label);
    if (finding.isPresent()) {
      throw new PublicationBlockedException(
          finding.orElseThrow().category(), "(credential-like artifact path)");
    }
  }

  /** RR-084 — nanoTime deadline for one archive scan. */
  private static long scanDeadline() {
    return System.nanoTime() + MAX_ARCHIVE_SCAN_MILLIS * 1_000_000L;
  }

  /** RR-084 — fail closed when the scan has run past its wall-clock budget. */
  static void assertScanWithinBudget(long deadlineNanos) throws IOException {
    if (System.nanoTime() > deadlineNanos) {
      throw new PublicationBlockedException("ARCHIVE_SCAN_TIME_BUDGET_EXCEEDED", "(archive)");
    }
  }

  static List<byte[]> nulSeparated(byte[] bytes) {
    List<byte[]> records = new ArrayList<>();
    int start = 0;
    for (int i = 0; i < bytes.length; i++) {
      if (bytes[i] == 0) {
        if (i > start) records.add(java.util.Arrays.copyOfRange(bytes, start, i));
        start = i + 1;
      }
    }
    if (start < bytes.length) records.add(java.util.Arrays.copyOfRange(bytes, start, bytes.length));
    return records;
  }

  /**
   * Parses one separately enumerated tracked or untracked {@code git ls-files -z} record from its
   * RAW bytes. The enumeration mode, never path text, selects the grammar. Tracked entries are
   * {@code <mode> <oid> <stage>\t<path>}; untracked entries carry the bare path. Path bytes on Unix
   * are arbitrary, so they are kept as bytes and only decoded as a bounded label — never used to
   * decide whether the content was inspected (RR-081).
   */
  static GitCandidate parseGitCandidate(byte[] record, boolean tracked) throws IOException {
    if (!tracked) {
      return new GitCandidate(
          new String(record, StandardCharsets.UTF_8), isStrictUtf8(record), null, false);
    }
    int tab = -1;
    for (int i = 0; i < record.length; i++) {
      if (record[i] == '\t') {
        tab = i;
        break;
      }
    }
    if (tab < 0 || tab == record.length - 1)
      throw new PublicationBlockedException("INVALID_GIT_INDEX_RECORD", "(repository)");
    byte[] pathBytes = java.util.Arrays.copyOfRange(record, tab + 1, record.length);
    boolean decodable = isStrictUtf8(pathBytes);
    String path = new String(pathBytes, StandardCharsets.UTF_8);

    String metadata = new String(record, 0, tab, StandardCharsets.UTF_8);
    String[] fields = metadata.split(" ");
    if (fields.length != 3
        || !fields[0].matches("(?:100644|100755|120000|160000)")
        || !isHexObjectId(fields[1])
        || !fields[2].matches("[0-3]")) {
      throw new PublicationBlockedException("INVALID_GIT_INDEX_RECORD", "(repository)");
    }
    boolean gitlink = "160000".equals(fields[0]);
    String objectId = fields[1];
    return new GitCandidate(path, decodable, objectId, gitlink);
  }

  static boolean isStrictUtf8(byte[] bytes) {
    try {
      StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
          .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
          .decode(java.nio.ByteBuffer.wrap(bytes));
      return true;
    } catch (java.nio.charset.CharacterCodingException e) {
      return false;
    }
  }

  private static boolean isHexObjectId(String value) {
    if (value == null || (value.length() != 40 && value.length() != 64)) return false;
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
      if (!hex) return false;
    }
    return true;
  }

  private static String safePath(String path) {
    if (path == null || path.isBlank()) return "(workspace)";
    String normalized = path.replace('\\', '/').replaceAll("[\\r\\n\\t]", "_");
    return normalized.length() > 300 ? normalized.substring(0, 300) + "..." : normalized;
  }

  public static final class PublicationBlockedException extends IOException {
    private final String category;
    private final String relativePath;

    public PublicationBlockedException(String category, String relativePath) {
      super("Publication blocked: " + category + " detected in " + relativePath);
      this.category = category;
      this.relativePath = relativePath;
    }

    public String category() {
      return category;
    }

    public String relativePath() {
      return relativePath;
    }
  }

  record GitCandidate(
      String relativePath, boolean pathDecodable, String objectId, boolean gitlink) {
    String label() {
      return pathDecodable ? relativePath : "(undecodable git path)";
    }
  }

  /** Callback shape shared with {@link #assertStreamSafe(String, InputStream)}. */
  interface StreamAssertion {
    void assertSafe(String label, InputStream content) throws IOException;
  }

  /**
   * Streams immutable Git blobs by object id through a single long-lived {@code git cat-file
   * --batch} child. Requests are issued one at a time and drained immediately, so the child's
   * stdout pipe can never fill while we are still writing to its stdin.
   */
  private static final class GitBlobReader implements AutoCloseable {
    private final Process process;
    private final InputStream out;
    private final java.io.OutputStream in;

    private GitBlobReader(Path repoRoot) throws IOException {
      this.process =
          new ProcessBuilder("git", "-C", repoRoot.toString(), "cat-file", "--batch")
              .redirectErrorStream(false)
              .start();
      this.out = new java.io.BufferedInputStream(process.getInputStream());
      this.in = process.getOutputStream();
    }

    private void scan(String objectId, String label, StreamAssertion assertion) throws IOException {
      in.write((objectId + "\n").getBytes(StandardCharsets.US_ASCII));
      in.flush();
      String header = readHeaderLine();
      String[] fields = header.split(" ");
      if (fields.length < 3 || !"blob".equals(fields[1])) {
        throw new PublicationBlockedException("GIT_BLOB_READ_FAILED", safePath(label));
      }
      long size;
      try {
        size = Long.parseLong(fields[2]);
      } catch (NumberFormatException e) {
        throw new PublicationBlockedException("GIT_BLOB_READ_FAILED", safePath(label));
      }
      FixedLengthInputStream body = new FixedLengthInputStream(out, size);
      try {
        assertion.assertSafe(label, body);
      } finally {
        // Always drain the member plus its trailing newline so the stream stays framed even when a
        // finding short-circuits the scan.
        body.drain();
        if (out.read() < 0) throw new EOFException("git cat-file ended before member padding");
      }
    }

    private String readHeaderLine() throws IOException {
      StringBuilder line = new StringBuilder();
      int value;
      while ((value = out.read()) >= 0) {
        if (value == '\n') return line.toString();
        line.append((char) value);
        if (line.length() > 512) {
          throw new PublicationBlockedException("GIT_BLOB_READ_FAILED", "(repository)");
        }
      }
      throw new PublicationBlockedException("GIT_BLOB_READ_FAILED", "(repository)");
    }

    @Override
    public void close() {
      try {
        in.close();
      } catch (IOException ignored) {
        // The child is destroyed below regardless.
      }
      process.destroy();
    }
  }

  private static final class FixedLengthInputStream extends InputStream {
    private final InputStream delegate;
    private long remaining;

    private FixedLengthInputStream(InputStream delegate, long remaining) {
      this.delegate = delegate;
      this.remaining = remaining;
    }

    @Override
    public int read() throws IOException {
      if (remaining == 0) return -1;
      int value = delegate.read();
      if (value < 0) throw new EOFException("archive member ended early");
      remaining--;
      return value;
    }

    @Override
    public int read(byte[] bytes, int offset, int length) throws IOException {
      if (remaining == 0) return -1;
      int requested = (int) Math.min(length, remaining);
      int read = delegate.read(bytes, offset, requested);
      if (read < 0) throw new EOFException("archive member ended early");
      remaining -= read;
      return read;
    }

    /** Consumes any unread member bytes so a shared framed stream stays aligned. */
    private void drain() throws IOException {
      byte[] scratch = new byte[8192];
      while (remaining > 0) {
        if (read(scratch, 0, scratch.length) < 0) break;
      }
    }
  }

  private static final class BoundedArchiveEntryInputStream extends FilterInputStream {
    private final String label;
    private final long[] totalBytes;
    private final long maxEntryBytes;
    private final long maxTotalBytes;
    private long entryBytes;
    private final long deadline;

    private BoundedArchiveEntryInputStream(
        InputStream delegate,
        String label,
        long[] totalBytes,
        long maxEntryBytes,
        long maxTotalBytes,
        long deadline) {
      super(delegate);
      this.deadline = deadline;
      this.label = label;
      this.totalBytes = totalBytes;
      this.maxEntryBytes = maxEntryBytes;
      this.maxTotalBytes = maxTotalBytes;
    }

    @Override
    public int read() throws IOException {
      assertScanWithinBudget(deadline);
      int value = in.read();
      assertScanWithinBudget(deadline);
      if (value != -1) count(1);
      return value;
    }

    @Override
    public int read(byte[] bytes, int offset, int length) throws IOException {
      assertScanWithinBudget(deadline);
      int read = in.read(bytes, offset, length);
      assertScanWithinBudget(deadline);
      if (read > 0) count(read);
      return read;
    }

    private void count(long bytes) throws IOException {
      entryBytes += bytes;
      totalBytes[0] += bytes;
      if (entryBytes > maxEntryBytes) {
        throw new PublicationBlockedException("ARCHIVE_MEMBER_TOO_LARGE", safePath(label));
      }
      if (totalBytes[0] > maxTotalBytes) {
        throw new PublicationBlockedException("ARCHIVE_INFLATED_SIZE_LIMIT_EXCEEDED", "(archive)");
      }
    }
  }
}
