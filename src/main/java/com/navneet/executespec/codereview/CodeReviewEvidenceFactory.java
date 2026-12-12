package com.navneet.executespec.codereview;

import java.util.*;

import com.navneet.executespec.reviewjob.ReviewEvidenceScope;

/** Builds validation authority from the exact bounded findings and source samples in the prompt. */
final class CodeReviewEvidenceFactory {
  private CodeReviewEvidenceFactory() {}

  static List<CodeReviewAgent.StaticFinding> includedFindings(
      CodeReviewAgent.AgentRequest request) {
    return request.staticFindings().stream()
        .sorted(Comparator.comparingInt(f -> CodeReviewAgent.severityRank(f.severity())))
        .limit(CodeReviewAgent.MAX_FINDINGS_IN_PROMPT)
        .toList();
  }

  static CodeReviewAgent.AgentResult validate(
      CodeReviewAgent.AgentRequest request, CodeReviewAgent.AgentResult result) {
    Map<ReviewEvidenceScope.Anchor, List<ReviewEvidenceScope.LineRange>> ranges = new HashMap<>();
    for (var sample : request.fileSamples()) {
      ranges
          .computeIfAbsent(
              new ReviewEvidenceScope.Anchor(sample.path(), "SOURCE"), k -> new ArrayList<>())
          .addAll(sample.visibleRanges());
    }
    var findings = includedFindings(request);
    var scope = new ReviewEvidenceScope(ranges);
    for (var issue : result.issues()) {
      if (!"LLM".equals(issue.source())) {
        if (findings.stream()
            .noneMatch(
                f ->
                    Objects.equals(f.ruleId(), issue.ruleId())
                        && Objects.equals(f.filePath(), issue.filePath())
                        && f.lineStart() == issue.lineStart()
                        && f.lineEnd() == issue.lineEnd()))
          throw new IllegalArgumentException(
              "static review reference does not match disclosed finding");
      } else {
        scope.require(issue.filePath(), "SOURCE", issue.lineStart(), issue.lineEnd());
      }
    }
    List<CodeReviewAgent.DroppedStatic> dropped = new ArrayList<>();
    for (var drop : result.droppedStaticFindings()) {
      // Optional coordinates may be omitted only when the disclosed rule identifies one finding.
      var matches =
          findings.stream()
              .filter(
                  f ->
                      Objects.equals(f.ruleId(), drop.ruleId())
                          && (drop.filePath() == null
                              || drop.filePath().isBlank()
                              || Objects.equals(f.filePath(), drop.filePath()))
                          && (drop.lineStart() == 0 || f.lineStart() == drop.lineStart()))
              .toList();
      if (matches.size() != 1)
        throw new IllegalArgumentException("ambiguous or absent dropped finding");
      var match = matches.getFirst();
      if (result.issues().stream()
          .anyMatch(
              i ->
                  Objects.equals(i.ruleId(), match.ruleId())
                      && Objects.equals(i.filePath(), match.filePath())
                      && i.lineStart() == match.lineStart()))
        throw new IllegalArgumentException("finding cannot be kept and dropped");
      dropped.add(
          new CodeReviewAgent.DroppedStatic(
              match.ruleId(), match.filePath(), match.lineStart(), drop.reason()));
    }
    return new CodeReviewAgent.AgentResult(
        result.summary(),
        result.issues(),
        List.copyOf(dropped),
        result.durationMs(),
        result.provider(),
        result.model());
  }
}
