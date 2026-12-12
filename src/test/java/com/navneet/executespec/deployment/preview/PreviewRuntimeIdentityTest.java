package com.navneet.executespec.deployment.preview;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

class PreviewRuntimeIdentityTest {
  @Test
  void finalStageHasRuntimeUser(@TempDir Path workspace) {
    var props = new PreviewProperties();
    props.getInteractive().setMcpInspectorEnabled(true);
    var gen = new DevDockerfileGenerator(props);
    for (var recipe :
        java.util.List.of(
            gen.generate(PreviewProjectType.RUST, workspace),
            gen.generateForCloudRun(PreviewProjectType.RUST, workspace),
            gen.generate(PreviewProjectType.RUST, workspace, PreviewMode.CLI_TERMINAL))) {
      assertThat(recipe)
          .doesNotContain("src/main.rs && cargo build")
          .contains("RUN cargo build --release");
    }
    for (var type : java.util.List.of(PreviewProjectType.NODE_BACKEND, PreviewProjectType.PYTHON)) {
      assertThat(gen.generate(type, workspace, PreviewMode.MCP_INSPECTOR))
          .contains("CMD [\"mcp-inspector\",")
          .doesNotContain("npx ", "--port 8080 --");
    }
    for (var type : PreviewProjectType.values()) {
      for (var file :
          java.util.List.of(
              gen.generateForCloudRun(type, workspace),
              gen.generate(type, workspace, PreviewMode.CLI_TERMINAL),
              gen.generate(type, workspace, PreviewMode.MCP_INSPECTOR))) {
        assertThat(file.substring(file.lastIndexOf("FROM ")))
            .as(type.name())
            .containsPattern("(?m)^USER (app|nginx)\\s*$");
      }
    }
  }

  @SuppressWarnings("unchecked")
  @Test
  void caddyUsesTheExactPortCapabilityAndRetriesUntilDeleted() throws Exception {
    var props = new PreviewProperties();
    var pool = new PreviewPortPool(props);
    var manager = new CaddyProxyManager(props, pool);
    var client = mock(HttpClient.class);
    ReflectionTestUtils.setField(manager, "httpClient", client);
    HttpResponse<String> response = mock(HttpResponse.class);
    when(client.send(any(), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
        .thenReturn(response);
    when(response.statusCode()).thenReturn(200);
    var a = "12345678-alpha";
    var b = "12345678-beta";
    manager.addRoute(a, pool.allocate(a));
    manager.addRoute(b, pool.allocate(b));
    assertThat(manager.buildUrl(a)).contains(pool.hostLabel(a)).isNotEqualTo(manager.buildUrl(b));
    when(response.statusCode()).thenReturn(503);
    manager.removeRoute(a);
    assertThat(manager.pending(a)).isTrue();
    assertThat(pool.getPort(a)).isPositive();
    when(response.statusCode()).thenReturn(204);
    manager.retryPending();
    assertThat(pool.getPort(a)).isNegative();
    assertThat(pool.getPort(b)).isPositive();
    pool.release(b);
  }
}
