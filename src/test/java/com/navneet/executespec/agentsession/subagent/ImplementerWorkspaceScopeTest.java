package com.navneet.executespec.agentsession.subagent;

import static org.assertj.core.api.Assertions.*;

import java.nio.file.Path;

import com.navneet.executespec.agentsession.entity.AgentSession;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ImplementerWorkspaceScopeTest {
  @TempDir Path workspace;

  @Test
  void ordinarySessionAndRunRootsRemainDistinctAndCanBeNarrowed() throws Exception {
    var scope = new ImplementerWorkspaceScope(workspace.toString());
    var session = new AgentSession();
    session.setId("session-1");
    assertThat(scope.resolve(session, "src"))
        .isEqualTo(workspace.toRealPath().resolve("agent-sessions/session-1/src"));
    session.setRunId("run-1");
    assertThat(scope.resolve(session, null)).isEqualTo(workspace.toRealPath().resolve("run-1"));
  }

  @Test
  void dotIdentifiersAreNotWorkspaceIdentities() {
    var scope = new ImplementerWorkspaceScope(workspace.toString());
    for (String id : new String[] {".", ".."}) {
      var session = new AgentSession();
      session.setId(id);
      assertThatThrownBy(() -> scope.resolve(session, null))
          .isInstanceOf(IllegalArgumentException.class);
      session.setId("session-1");
      session.setRunId(id);
      assertThatThrownBy(() -> scope.resolve(session, null))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }
}
