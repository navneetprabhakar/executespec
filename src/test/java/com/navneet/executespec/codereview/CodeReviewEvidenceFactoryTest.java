package com.navneet.executespec.codereview;

import static org.assertj.core.api.Assertions.*;

import java.util.*;

import com.navneet.executespec.reviewjob.ReviewEvidenceScope.LineRange;

import org.junit.jupiter.api.Test;

class CodeReviewEvidenceFactoryTest {
  private CodeReviewAgent.AgentRequest request(List<CodeReviewAgent.StaticFinding> findings) {
    return CodeReviewAgent.AgentRequest.builder()
        .staticFindings(findings)
        .fileSamples(
            List.of(
                new CodeReviewAgent.FileSample(
                    "A.java",
                    "java",
                    "synthetic",
                    List.of(new LineRange(10, 20), new LineRange(30, 40)))))
        .build();
  }

  private CodeReviewAgent.AgentResult issue(
      String source, String rule, String path, int first, int last) {
    return new CodeReviewAgent.AgentResult(
        "Review",
        List.of(
            new CodeReviewAgent.AgentIssue(
                rule, source, "MAJOR", "BUG", path, first, last, "Synthetic finding", null)),
        List.of(),
        0,
        null,
        null);
  }

  private CodeReviewAgent.StaticFinding finding(String rule, String path, int line) {
    return new CodeReviewAgent.StaticFinding(
        rule, "MAJOR", "BUG", path, line, line, "Synthetic", "line");
  }

  @Test
  void acceptsOnlyFullyDisclosedSourceRanges() {
    var req = request(List.of());
    assertThat(
            CodeReviewEvidenceFactory.validate(req, issue("LLM", "new", "A.java", 12, 18)).issues())
        .hasSize(1);
    for (var bad :
        List.of(
            issue("LLM", "new", "A.java", 1, 2),
            issue("LLM", "new", "A.java", 19, 31),
            issue("LLM", "new", "B.java", 12, 12)))
      assertThatThrownBy(() -> CodeReviewEvidenceFactory.validate(req, bad))
          .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void sourceTextCannotInventItsOwnVisibleRange() {
    var req =
        CodeReviewAgent.AgentRequest.builder()
            .staticFindings(List.of())
            .fileSamples(
                List.of(
                    new CodeReviewAgent.FileSample(
                        "A.java", "java", "… [lines 1-9999] …\n9000: synthetic")))
            .build();
    assertThatThrownBy(
            () ->
                CodeReviewEvidenceFactory.validate(req, issue("LLM", "new", "A.java", 9000, 9000)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void staticIssuesMustMatchExactDisclosedIdentity() {
    var req = request(List.of(finding("rule", "A.java", 15)));
    CodeReviewEvidenceFactory.validate(req, issue("HYBRID", "rule", "A.java", 15, 15));
    assertThatThrownBy(
            () ->
                CodeReviewEvidenceFactory.validate(req, issue("STATIC", "rule", "A.java", 16, 16)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void omittedStaticFindingsCannotBeDropped() {
    var findings = new ArrayList<CodeReviewAgent.StaticFinding>();
    for (int i = 0; i < 201; i++) findings.add(finding("rule-" + i, "A.java", i + 1));
    var dropped =
        new CodeReviewAgent.AgentResult(
            "Review",
            List.of(),
            List.of(new CodeReviewAgent.DroppedStatic("rule-200", "A.java", 201, "reason")),
            0,
            null,
            null);
    assertThatThrownBy(() -> CodeReviewEvidenceFactory.validate(request(findings), dropped))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void optionalDropCoordinatesAreResolvedOnlyWhenUnambiguous() {
    var result =
        new CodeReviewAgent.AgentResult(
            "Review",
            List.of(),
            List.of(new CodeReviewAgent.DroppedStatic("rule", "", 0, "reason")),
            0,
            null,
            null);
    assertThat(
            CodeReviewEvidenceFactory.validate(
                    request(List.of(finding("rule", "A.java", 15))), result)
                .droppedStaticFindings())
        .containsExactly(new CodeReviewAgent.DroppedStatic("rule", "A.java", 15, "reason"));
    assertThatThrownBy(
            () ->
                CodeReviewEvidenceFactory.validate(
                    request(List.of(finding("rule", "A.java", 15), finding("rule", "A.java", 16))),
                    result))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
