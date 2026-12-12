package com.navneet.executespec.deployment.credential;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.io.InputStream;
import java.util.Optional;

import com.google.auth.oauth2.ServiceAccountCredentials;

import org.junit.jupiter.api.Test;

class DeploymentCredentialBindingTest {
  final DeploymentCredentialRepository repository = mock(DeploymentCredentialRepository.class);
  final CredentialEncryptionService encryption = mock(CredentialEncryptionService.class);
  final UserGcpCredentialProvider provider = new UserGcpCredentialProvider(repository, encryption);

  DeploymentCredential row() {
    return DeploymentCredential.builder()
        .id("credential-1")
        .userId("user-1")
        .projectId("product-project")
        .cloudProvider("GCP")
        .gcpProjectId("cloud-project")
        .encryptedData(new byte[] {1})
        .build();
  }

  @Test
  void projectResolutionBindsIdentityAndTargetFromOneRow() {
    var row = row();
    when(repository.findByUserIdAndProjectIdAndCloudProvider("user-1", "product-project", "GCP"))
        .thenReturn(Optional.of(row));
    when(encryption.decrypt(row.getEncryptedData())).thenReturn(new byte[] {123, 125});
    var credentials = mock(ServiceAccountCredentials.class);
    try (var parser =
        mockStatic(
            ServiceAccountCredentials.class,
            withSettings().mockMaker(org.mockito.MockMakers.INLINE))) {
      parser
          .when(() -> ServiceAccountCredentials.fromStream(any(InputStream.class)))
          .thenReturn(credentials);
      var resolved = provider.resolveForDeployment("user-1", "product-project");
      assertThat(resolved.credentialId()).isEqualTo("credential-1");
      assertThat(resolved.gcpProjectId()).isEqualTo("cloud-project");
      assertThat(resolved.credentials()).isSameAs(credentials);
      verify(repository, never()).findUserDefault(any(), any());
    }
  }

  @Test
  void recordedBindingDoesNotResolveTheCurrentDefault() {
    var row = row();
    when(repository.findById("credential-1")).thenReturn(Optional.of(row));
    when(encryption.decrypt(row.getEncryptedData())).thenReturn(new byte[] {123, 125});
    var credentials = mock(ServiceAccountCredentials.class);
    try (var parser =
        mockStatic(
            ServiceAccountCredentials.class,
            withSettings().mockMaker(org.mockito.MockMakers.INLINE))) {
      parser
          .when(() -> ServiceAccountCredentials.fromStream(any(InputStream.class)))
          .thenReturn(credentials);
      assertThat(provider.resolveRecorded("user-1", "credential-1", "cloud-project").credentials())
          .isSameAs(credentials);
      verify(repository, never()).findUserDefault(any(), any());
    }
  }

  @Test
  void absentOrChangedIdentityRefusesBeforeDecryption() {
    var row = row();
    when(repository.findById("credential-1")).thenReturn(Optional.of(row));
    assertThatThrownBy(() -> provider.resolveRecorded("user-1", null, "cloud-project"))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> provider.resolveRecorded("user-2", "credential-1", "cloud-project"))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> provider.resolveRecorded("user-1", "credential-1", "changed-project"))
        .isInstanceOf(IllegalStateException.class);
    row.setCloudProvider("OTHER");
    assertThatThrownBy(() -> provider.resolveRecorded("user-1", "credential-1", "cloud-project"))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(encryption);
  }
}
