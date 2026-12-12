package com.navneet.executespec.agentsession.subagent;

import static org.assertj.core.api.Assertions.*;

import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

class ImplementerVerificationTrackerTest {
  private String build(int exit) throws Exception {
    return new ObjectMapper()
        .writeValueAsString(
            Map.of(
                "ok",
                true,
                "content",
                "command=mvn test\ncwd=.\nsource=detected\nsmokeSignal=EXECUTED\nnoOp=false\nexit="
                    + exit
                    + "\noutput:\nsynthetic result"));
  }

  @Test
  void failedMutationAndTransportOnlyBuildCannotCertifyCompletion() {
    var evidence = new ImplementerVerificationTracker();
    evidence.called("writeFile", "write");
    evidence.returned("write", "{\"ok\":false}");
    evidence.called("buildProject", "build");
    evidence.returned("build", "{\"ok\":true}");
    assertThat(evidence.mutationSucceeded()).isFalse();
    assertThat(evidence.verified()).isFalse();
  }

  @Test
  void laterMutationInvalidatesGreenAndNonzeroBuildRemainsRed() throws Exception {
    var evidence = new ImplementerVerificationTracker();
    evidence.called("writeFile", "write");
    evidence.returned("write", "{\"ok\":true}");
    evidence.called("buildProject", "build");
    evidence.returned("build", build(0));
    assertThat(evidence.mutationSucceeded()).isTrue();
    assertThat(evidence.verified()).isTrue();
    evidence.called("editFile", "edit");
    evidence.returned("edit", "{\"ok\":true}");
    assertThat(evidence.verified()).isFalse();
    evidence.called("buildProject", "red");
    evidence.returned("red", build(1));
    assertThat(evidence.verified()).isFalse();
  }

  @Test
  void delayedBuildCannotVerifyLaterMutation() throws Exception {
    var evidence = new ImplementerVerificationTracker();
    evidence.called("buildProject", "old");
    evidence.called("writeFile", "write");
    evidence.returned("write", "{\"ok\":true}");
    evidence.returned("old", build(0));
    assertThat(evidence.verified()).isFalse();
  }

  @Test
  void workspaceTestsRequireActualPassingEvidence() throws Exception {
    var evidence = new ImplementerVerificationTracker();
    evidence.called("runWorkspaceTests", "tests");
    var json = new ObjectMapper();
    evidence.returned(
        "tests",
        json.writeValueAsString(
            Map.of(
                "ok",
                true,
                "content",
                json.writeValueAsString(
                    Map.of(
                        "available",
                        true,
                        "verified",
                        true,
                        "passed",
                        2,
                        "failed",
                        0,
                        "errors",
                        0)))));
    assertThat(evidence.verified()).isTrue();
    evidence.called("runWorkspaceTests", "unavailable");
    evidence.returned(
        "unavailable",
        json.writeValueAsString(Map.of("ok", true, "content", "{\"available\":false}")));
    assertThat(evidence.verified()).isFalse();
  }
}
