package com.navneet.executespec.deployment.preview.engine;

import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import com.navneet.executespec.testgen.BoundedProcess;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Builds + tags + pushes a preview image to the local/shared registry.
 *
 * <p>Each build has a unique transport tag. Only its registry digest is handed to the engine.
 */
@Component
public class PreviewImagePusher {

  private static final Logger log = LoggerFactory.getLogger(PreviewImagePusher.class);

  public record PushResult(String imageRef, boolean skippedBuild) {}

  /**
   * Build the image from the generated Dockerfile + workspace; push to the registry; return the
   * fully-qualified image ref.
   *
   * @param registryUrl host[:port] for the registry
   * @param runId main app run id
   * @param workspace dir containing the Dockerfile + app source
   * @param dockerfile Dockerfile path (relative or absolute)
   */
  public PushResult buildAndPush(
      String registryUrl, String runId, Path workspace, Path dockerfile) {
    if (registryUrl == null || registryUrl.isBlank()) {
      throw new IllegalArgumentException("registryUrl missing");
    }
    if (!dockerfile.toAbsolutePath().normalize().startsWith(workspace.toAbsolutePath().normalize()))
      throw new IllegalArgumentException("Preview Dockerfile outside staged workspace");
    String version =
        exec(
                List.of("docker", "version", "--format", "{{.Server.Version}}"),
                Duration.ofSeconds(20))
            .trim();
    if (version.isBlank()) throw new IllegalStateException("Missing builder version");
    String fingerprint = workspaceSha(workspace, version);
    String repository = registryUrl + "/preview/" + sanitize(runId);
    String imageRef = repository + ":" + java.util.UUID.randomUUID();

    log.info("[{}] docker build → {}", runId, imageRef);
    List<String> buildCmd =
        new ArrayList<>(
            List.of(
                "docker",
                "build",
                "-f",
                dockerfile.toAbsolutePath().toString(),
                "-t",
                imageRef,
                "--label",
                "executespec.preview-run=true",
                "--label",
                "executespec.run-id=" + sanitize(runId),
                "--label",
                "executespec.sha=" + fingerprint,
                workspace.toAbsolutePath().toString()));
    exec(buildCmd, Duration.ofMinutes(15));

    if (!workspaceSha(workspace, version).equals(fingerprint))
      throw new IllegalStateException("Preview input changed during build");
    var receipt = exec(List.of("docker", "push", imageRef), Duration.ofMinutes(10));
    return new PushResult(repository + "@" + digest(receipt), false);
  }

  static String digest(String receipt) {
    var matcher =
        java.util.regex.Pattern.compile(
                "(?m)^(?:[^\\s]+: )?digest: (sha256:[a-f0-9]{64}) size: [0-9]+\\s*$")
            .matcher(receipt);
    if (!matcher.find()) throw new IllegalStateException("Missing registry digest");
    String digest = matcher.group(1);
    if (matcher.find()) throw new IllegalStateException("Ambiguous registry digest");
    return digest;
  }

  static String workspaceSha(Path root, String version) {
    try (var files = java.nio.file.Files.walk(root)) {
      var hash = MessageDigest.getInstance("SHA-256");
      try (var stream =
          new java.io.DataOutputStream(
              new java.security.DigestOutputStream(
                  java.io.OutputStream.nullOutputStream(), hash))) {
        stream.writeUTF(version);
        for (Path path : files.sorted().toList()) {
          if (java.nio.file.Files.isSymbolicLink(path))
            throw new IllegalStateException("Unsupported link in staged workspace");
          stream.writeUTF(root.relativize(path).toString());
          stream.writeUTF(
              java.nio.file.attribute.PosixFilePermissions.toString(
                  java.nio.file.Files.getPosixFilePermissions(path)));
          if (java.nio.file.Files.isDirectory(path)) {
            stream.writeLong(-1);
            continue;
          }
          if (!java.nio.file.Files.isRegularFile(path))
            throw new IllegalStateException("Unsupported build input");
          long size = java.nio.file.Files.size(path);
          stream.writeLong(size);
          if (java.nio.file.Files.copy(path, stream) != size)
            throw new IllegalStateException("Build input changed");
        }
      }
      return java.util.HexFormat.of().formatHex(hash.digest());
    } catch (Exception failure) {
      throw new IllegalStateException("Unable to fingerprint staged preview", failure);
    }
  }

  private static String sanitize(String s) {
    return s == null ? "unknown" : s.toLowerCase().replaceAll("[^a-z0-9-]", "-");
  }

  private static String exec(List<String> cmd, Duration timeout) {
    try {
      ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
      var result = BoundedProcess.runTail(pb, timeout, 8000);
      if (!result.finished()) throw new RuntimeException("timed out: " + cmd);
      if (result.exitCode() != 0)
        throw new RuntimeException(
            "exit=" + result.exitCode() + " cmd=" + cmd + " output=" + result.output());
      return result.output();
    } catch (Exception e) {
      if (e instanceof RuntimeException r) throw r;
      throw new RuntimeException(e);
    }
  }
}
