package com.navneet.executespec.deployment.engine;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.Optional;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.auth.oauth2.GoogleCredentials;
import com.navneet.executespec.contractsurface.BrownfieldHttpContractGuard;
import com.navneet.executespec.deployment.DockerfileGenerator;
import com.navneet.executespec.deployment.WorkspaceRestoreService;
import com.navneet.executespec.deployment.credential.UserGcpCredentialProvider;
import com.navneet.executespec.integration.RunWorkspaceAuthorityService;
import com.navneet.executespec.integration.scm.PublicationAdmissionService;
import com.navneet.executespec.sse.SseBroadcaster;
import com.navneet.executespec.state.StateStore;
import com.navneet.executespec.state.entity.Deployment;
import com.navneet.executespec.state.repository.DeploymentRepository;

import org.junit.jupiter.api.Test;

class DeployEngineCredentialBindingTest {
  final UserGcpCredentialProvider provider = mock(UserGcpCredentialProvider.class);
  final UserCloudRunDeployer cloud = mock(UserCloudRunDeployer.class);
  final DeploymentRepository repository = mock(DeploymentRepository.class);
  final StateStore state = mock(StateStore.class);
  final PublicationAdmissionService admission = mock(PublicationAdmissionService.class);
  final BrownfieldHttpContractGuard contracts = mock(BrownfieldHttpContractGuard.class);
  final DeployEngineOrchestrator service =
      new DeployEngineOrchestrator(
          provider,
          cloud,
          mock(UserImageBuilder.class),
          mock(WorkspaceRestoreService.class),
          mock(DockerfileGenerator.class),
          repository,
          state,
          mock(SseBroadcaster.class),
          new ObjectMapper(),
          admission,
          contracts);

  @Test
  void incompatibleWorkspaceClosesAdmissionBeforePersistenceOrCloud() throws Exception {
    var run =
        com.navneet.executespec.state.entity.PipelineRun.builder()
            .runId("run")
            .status("COMPLETE")
            .build();
    when(state.findRun("run")).thenReturn(Optional.of(run));
    var lease = mock(RunWorkspaceAuthorityService.Lease.class);
    when(admission.assertEligible(run)).thenReturn(admissionWithLease(lease));
    when(contracts.hasBaseline("run")).thenReturn(true);
    doThrow(new IllegalStateException("contract mismatch")).when(contracts).assertCompatible("run");
    assertThatThrownBy(
            () ->
                service.deployCloudRunDirect(
                    "run", "actor", "region", java.util.Map.of(), null, "/", 8080))
        .hasMessage("contract mismatch");
    verify(lease).close();
    verifyNoInteractions(cloud, provider, repository);
  }

  Deployment deployment() {
    var row = new Deployment();
    row.setId("deployment-1");
    row.setUserId("user-1");
    row.setRunId("run-1");
    row.setDeploymentPath("CLOUD_RUN_DIRECT");
    row.setCredentialId("credential-1");
    row.setGcpProject("cloud-project");
    row.setGcpRegion("region");
    row.setServiceName("service");
    row.setRevisionName("revision");
    when(repository.findById("deployment-1")).thenReturn(Optional.of(row));
    return row;
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
  void healthResultControlsLiveSettlementAndRetainsResourceIdentity(boolean healthy)
      throws Exception {
    var row = deployment();
    row.setVersionTag("synthetic-v1");
    var images = mock(UserImageBuilder.class);
    var restore = mock(WorkspaceRestoreService.class);
    var dockerfiles = mock(DockerfileGenerator.class);
    var events = mock(SseBroadcaster.class);
    var worker =
        new DeployEngineOrchestrator(
            provider,
            cloud,
            images,
            restore,
            dockerfiles,
            repository,
            state,
            events,
            new ObjectMapper(),
            admission,
            contracts);
    var root = java.nio.file.Path.of("/synthetic/workspace");
    when(restore.ensureWorkspaceAvailable("run-1")).thenReturn(root);
    var strategy = mock(com.navneet.executespec.deployment.strategy.DeploymentStrategy.class);
    when(strategy.type()).thenReturn(Deployment.DeployStrategy.UNKNOWN);
    when(dockerfiles.detectAndGenerate(root)).thenReturn(strategy);
    when(images.build(any(), anyString(), anyString(), eq(root), anyString(), anyString()))
        .thenReturn(
            new UserImageBuilder.BuildResult(
                "synthetic-image", "synthetic-build-log", "synthetic-build-id"));
    when(cloud.deploy(
            any(),
            anyString(),
            anyString(),
            anyString(),
            anyString(),
            anyInt(),
            anyMap(),
            anyBoolean()))
        .thenReturn(
            new UserCloudRunDeployer.DeployResult(
                "https://synthetic.example.test", "new-revision"));
    when(cloud.healthCheck(anyString(), nullable(String.class))).thenReturn(healthy);
    org.springframework.test.util.ReflectionTestUtils.invokeMethod(
        worker,
        "executePathA",
        row,
        mock(GoogleCredentials.class),
        "cloud-project",
        "region",
        java.util.Map.of(),
        new com.navneet.executespec.state.entity.PipelineRun(),
        root,
        new PublicationAdmissionService.Admission("a".repeat(64), "PUBLICATION_ELIGIBLE"));
    assertThat(row.getStatus())
        .isEqualTo(healthy ? Deployment.DeployStatus.LIVE : Deployment.DeployStatus.FAILED);
    assertThat(row.getServiceUrl()).isEqualTo("https://synthetic.example.test");
    assertThat(row.getRevisionName()).isEqualTo("new-revision");
    var captured = org.mockito.ArgumentCaptor.forClass(com.navneet.executespec.sse.RunEvent.class);
    verify(events, atLeastOnce()).emit(eq("run-1"), captured.capture());
    if (!healthy) {
      assertThat(row.getErrorMessage()).contains("health check");
      assertThat(captured.getAllValues().toString()).doesNotContain("DEPLOY_LIVE");
    }
  }

  @Test
  void rollbackAndDestroyUseRecordedCredential() throws Exception {
    deployment();
    var credentials = mock(GoogleCredentials.class);
    when(provider.resolveRecorded("user-1", "credential-1", "cloud-project"))
        .thenReturn(
            new UserGcpCredentialProvider.ResolvedCredential(
                "credential-1", "cloud-project", credentials));
    service.rollback("deployment-1", "user-1");
    service.destroy("deployment-1", "user-1");
    verify(cloud).rollbackToRevision(credentials, "cloud-project", "region", "service", "revision");
    verify(cloud).deleteService(credentials, "cloud-project", "region", "service");
    verify(provider, never()).getCredentialsOrThrow(anyString());
  }

  @Test
  void wrongOwnerCannotResolveCredentialsOrMutateDeployment() {
    deployment();
    assertThatThrownBy(() -> service.destroy("deployment-1", "user-2"))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(provider, cloud);
    verify(repository, never()).save(any());
  }

  @Test
  void unavailableRecordedCredentialPreventsCloudAndStatusMutation() {
    deployment();
    when(provider.resolveRecorded("user-1", "credential-1", "cloud-project"))
        .thenThrow(new IllegalStateException("Recorded credential unavailable"));
    assertThatThrownBy(() -> service.destroy("deployment-1", "user-1"))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(cloud);
    verify(repository, never()).save(any());
  }

  private static PublicationAdmissionService.Admission admissionWithLease(
      RunWorkspaceAuthorityService.Lease lease) throws Exception {
    var constructor =
        PublicationAdmissionService.Admission.class.getDeclaredConstructor(
            String.class,
            String.class,
            RunWorkspaceAuthorityService.Lease.class,
            com.navneet.executespec.integration.scm.PublicationPreparationService
                .RequiredPreparation.class);
    constructor.setAccessible(true);
    return constructor.newInstance("a".repeat(64), "PUBLICATION_ELIGIBLE", lease, null);
  }
}
