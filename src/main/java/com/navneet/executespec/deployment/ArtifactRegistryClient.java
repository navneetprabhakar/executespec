package com.navneet.executespec.deployment;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;

import com.navneet.executespec.testgen.BoundedProcess;

import org.springframework.stereotype.Service;

import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
public class ArtifactRegistryClient {

  private static final int BUILD_LOG_MAX_CHARS = 8000;

  private final DeploymentProperties props;

  public ArtifactRegistryClient(DeploymentProperties props) {
    this.props = props;
  }

  /**
   * Build Docker image locally.
   *
   * @return full image URI (used as the tag)
   */
  public BuildResult buildImage(Path workspacePath, String versionTag)
      throws IOException, InterruptedException {

    String imageTag = fullImageUri(versionTag);

    ProcessBuilder pb =
        new ProcessBuilder("docker", "build", "--platform", "linux/amd64", "-t", imageTag, ".")
            .directory(workspacePath.toFile())
            .redirectErrorStream(true);

    var process =
        BoundedProcess.runTail(
            pb, Duration.ofSeconds(props.docker().buildTimeoutSeconds()), BUILD_LOG_MAX_CHARS);
    String output = process.output();
    boolean finished = process.finished();

    if (!finished) {
      throw new IOException(
          "Docker build timed out after " + props.docker().buildTimeoutSeconds() + "s");
    }

    if (process.exitCode() != 0) {
      if (output.contains("Cannot connect to the Docker daemon")) {
        throw new IOException("Docker is not running. Start Docker Desktop and retry.");
      }
      throw new IOException(
          "Docker build failed (exit " + process.exitCode() + "): " + tailOf(output, 500));
    }

    log.info("Docker image built: {}", imageTag);
    return new BuildResult(imageTag, output);
  }

  /** Push image to Artifact Registry. */
  public void pushImage(String imageTag) throws IOException, InterruptedException {
    ProcessBuilder pb = new ProcessBuilder("docker", "push", imageTag).redirectErrorStream(true);

    var process = BoundedProcess.runTail(pb, Duration.ofMinutes(10), BUILD_LOG_MAX_CHARS);
    String output = process.output().trim();
    boolean finished = process.finished();

    if (!finished) {
      throw new IOException("Docker push timed out after 10 minutes for " + imageTag);
    }

    if (process.exitCode() != 0) {
      throw new IOException(
          "Docker push failed (exit " + process.exitCode() + "): " + tailOf(output, 500));
    }
    log.info("Image pushed: {}", imageTag);
  }

  /** Full image URI: {host}/{project}/{repo}/{tag} */
  public String fullImageUri(String versionTag) {
    return "%s/%s/%s/%s"
        .formatted(
            props.artifactRegistry().host(),
            props.gcpProject(),
            props.artifactRegistry().repository(),
            versionTag);
  }

  private String tailOf(String s, int maxLen) {
    return s.length() <= maxLen ? s : "..." + s.substring(s.length() - maxLen);
  }

  public record BuildResult(String imageTag, String buildLog) {}
}
