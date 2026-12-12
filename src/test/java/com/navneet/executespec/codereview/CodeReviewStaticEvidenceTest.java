package com.navneet.executespec.codereview;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.*;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.navneet.executespec.codereview.entity.CodeReviewScan;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

class CodeReviewStaticEvidenceTest {
  private final ObjectMapper json = new ObjectMapper();

  @ParameterizedTest
  @ValueSource(strings = {"", "invalid", "{}", "null", "[]", "{\"results\": []}"})
  void absentOrMalformedOutputCannotEstablishCleanStaticEvidence(String body) {
    var parsed = new SemgrepRunner(json).parse(body);
    assertThat(parsed.failureReason()).isNotBlank();
  }

  @Test
  void validEmptyResultsAreDistinctFromPartialResultsWithErrors() {
    var runner = new SemgrepRunner(json);
    var complete = runner.parse("{\"results\":[],\"paths\":{\"scanned\":[]},\"errors\":[]}");
    assertThat(complete.failureReason()).isNull();
    var failed = runner.parse("{\"results\":[],\"paths\":{\"scanned\":[]},\"errors\":[{}]}");
    assertThat(failed.failureReason()).isNotBlank();
  }

  @Test
  void processFailureAndInvalidJsonRemainQualifiedThroughStagingPromptAndReport(@TempDir Path root)
      throws Exception {
    var runner = new SemgrepRunner(json);
    ReflectionTestUtils.setField(runner, "ruleset", "synthetic");
    ReflectionTestUtils.setField(runner, "timeoutSeconds", 5);
    Path binary = root.resolve("synthetic-static-tool");
    ReflectionTestUtils.setField(runner, "semgrepBinary", binary.toString());
    for (int exit : List.of(0, 2)) {
      Files.writeString(
          binary,
          "#!/bin/sh\nif [ \"$1\" = \"--version\" ]; then exit 0; fi\nprintf '%s' 'invalid'\nexit "
              + exit
              + "\n");
      assertThat(binary.toFile().setExecutable(true)).isTrue();
      var result = runner.scan(root);
      assertThat(result.evidenceStatus()).isEqualTo(SemgrepRunner.EvidenceStatus.FAILED);
      // Existing staged JSON fields survive replay; no new payload field is needed.
      var replay = json.readValue(json.writeValueAsString(result), SemgrepRunner.ScanResult.class);
      assertThat(replay.evidenceStatus()).isEqualTo(SemgrepRunner.EvidenceStatus.FAILED);
      var request =
          CodeReviewAgent.AgentRequest.builder()
              .repoFullName("synthetic/repo")
              .languages(List.of())
              .staticFindings(List.of())
              .fileSamples(List.of())
              .scanCoverage(CodeReviewAgent.ScanCoverage.COMPLETE)
              .staticEvidence(replay.evidenceStatus())
              .build();
      assertThat(new CodeReviewAgent(null, null, null, null).composeUserPrompt(request))
          .contains("Static analysis evidence: FAILED");
      String report =
          CodeReviewMarkdownRenderer.render(
              CodeReviewScan.builder().build(),
              new CodeReviewAgent.AgentResult(
                  "Available evidence only", List.of(), List.of(), 0, null, null),
              List.of(),
              0,
              replay.evidenceStatus());
      assertThat(report)
          .contains("Static analysis evidence:** FAILED", "does not establish a clean repository")
          .doesNotContain("clean scan");
    }
  }
}
