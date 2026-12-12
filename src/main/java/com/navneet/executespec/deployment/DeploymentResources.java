package com.navneet.executespec.deployment;

import java.io.IOException;
import java.util.List;
import java.util.Objects;

import com.navneet.executespec.state.entity.Deployment;
import com.navneet.executespec.state.entity.Deployment.DeployStatus;
import com.navneet.executespec.state.repository.DeploymentRepository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@RequiredArgsConstructor
@Slf4j
public class DeploymentResources {
  private final DeploymentRepository rows;
  private final JdbcTemplate jdbc;
  private final jakarta.persistence.EntityManager manager;
  private final DeploymentProperties props;
  private final CloudRunClient cloud;
  private final ArtifactRegistryClient registry;

  private List<Deployment> lock(Deployment d) {
    if (d.getDeploymentPath() != null
        || !Objects.equals(props.gcpProject(), d.getGcpProject())
        || !Objects.equals(props.gcpRegion(), d.getGcpRegion())
        || d.getServiceName() == null
        || !d.getServiceName().matches("demo-[a-z0-9-]+"))
      throw new IllegalStateException("Deployment target mismatch");
    jdbc.query(
        "select pg_advisory_xact_lock(hashtextextended(?, 0))",
        rs -> {},
        "deployment:" + d.getServiceName());
    var versions =
        rows.findByServiceNameAndGcpProjectAndGcpRegion(
            d.getServiceName(), d.getGcpProject(), d.getGcpRegion());
    versions.forEach(manager::refresh);
    if (versions.stream()
        .anyMatch(row -> !d.getRunId().equals(row.getRunId()) || row.getDeploymentPath() != null))
      throw new IllegalStateException("Deployment service identity collision");
    return versions;
  }

  private Deployment exact(Deployment d, List<Deployment> versions) {
    return versions.stream().filter(row -> row.getId().equals(d.getId())).findFirst().orElseThrow();
  }

  @Transactional
  public void register(Deployment d) {
    if (lock(d).stream().anyMatch(row -> row.getImageUri().equals(d.getImageUri())))
      throw new IllegalStateException("Deployment target busy");
    rows.save(d);
  }

  @Transactional
  public void rollback(Deployment target) throws IOException, InterruptedException {
    var row = exact(target, lock(target));
    if (row.getStatus() != DeployStatus.LIVE || row.getRevisionName() == null)
      throw new IllegalStateException("Revision unavailable");
    cloud.rollbackToRevision(row.getServiceName(), row.getRevisionName());
  }

  @Transactional
  public boolean request(Deployment target, boolean ttl) {
    var row = exact(target, lock(target));
    if (row.getStatus() == DeployStatus.DELETED) return false;
    if (row.getStatus() == DeployStatus.CLEANING_UP) return true;
    if (row.getStatus() != DeployStatus.LIVE && (ttl || row.getStatus() != DeployStatus.FAILED))
      throw new IllegalStateException("Deployment not eligible for deletion");
    if (ttl && java.time.Instant.parse(row.getTtlExpiresAt()).isAfter(java.time.Instant.now()))
      return false;
    row.setStatus(DeployStatus.CLEANING_UP);
    return true;
  }

  @Transactional
  public void settleService(Deployment target) throws IOException, InterruptedException {
    var versions = lock(target);
    var row = exact(target, versions);
    if (row.getStatus() == DeployStatus.DELETED || row.isCleanupServiceSettled()) return;
    if (row.getStatus() != DeployStatus.CLEANING_UP)
      throw new IllegalStateException("Missing cleanup request");
    var peers =
        versions.stream()
            .filter(
                v ->
                    !row.getId().equals(v.getId())
                        && v.getStatus() != DeployStatus.DELETED
                        && !v.isCleanupServiceSettled())
            .toList();
    if (peers.stream()
        .anyMatch(
            v ->
                v.getStatus() != DeployStatus.LIVE
                    && v.getStatus() != DeployStatus.CLEANING_UP
                    && v.getStatus() != DeployStatus.FAILED))
      throw new IllegalStateException("Deployment still in progress");
    var serving = cloud.servingRevision(row.getServiceName());
    if (serving.isPresent()) {
      if (serving.get().equals(row.getRevisionName())) {
        if (peers.stream().anyMatch(v -> v.getStatus() == DeployStatus.LIVE))
          throw new IllegalStateException("Serving revision still shared");
        cloud.deleteService(row.getServiceName());
      } else if (peers.stream().noneMatch(v -> serving.get().equals(v.getRevisionName()))) {
        throw new IllegalStateException("Serving revision unowned");
      }
    }
    row.setCleanupServiceSettled(true);
  }

  @Transactional
  public boolean settleImage(Deployment target) throws IOException, InterruptedException {
    var versions = lock(target);
    var row = exact(target, versions);
    if (row.getStatus() == DeployStatus.DELETED) return false;
    if (!row.isCleanupServiceSettled()
        || row.getStatus() != DeployStatus.CLEANING_UP
        || !registry.fullImageUri(row.getVersionTag()).equals(row.getImageUri())
        || versions.stream()
            .anyMatch(
                v -> !v.getId().equals(row.getId()) && row.getImageUri().equals(v.getImageUri())))
      throw new IllegalStateException("Image cleanup ownership uncertain");
    cloud.deleteImage(row.getImageUri());
    row.markDeleted();
    return true;
  }
}
