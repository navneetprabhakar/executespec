package com.navneet.executespec.reviewjob;

import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;

/** Validates the advertised terminal-tool shape before any review result is staged. */
public final class ReviewSubmissionValidator {
  private ReviewSubmissionValidator() {}

  public static void codeReview(JsonNode root) {
    object(root, Set.of("summary", "issues", "droppedStaticFindings"));
    text(root, "summary", false);
    array(root, "issues", true);
    for (var issue : root.path("issues")) {
      object(
          issue,
          Set.of(
              "fingerprintRuleId",
              "source",
              "severity",
              "category",
              "filePath",
              "lineStart",
              "lineEnd",
              "message",
              "suggestedFix"));
      for (String key : Set.of("fingerprintRuleId", "category", "filePath", "message"))
        text(issue, key, true);
      enumeration(issue, "source", Set.of("STATIC", "LLM", "HYBRID"));
      enumeration(issue, "severity", Set.of("CRITICAL", "MAJOR", "MINOR", "INFO"));
      positiveLine(issue, "lineStart");
      positiveLine(issue, "lineEnd");
      require(
          issue.path("lineEnd").intValue() >= issue.path("lineStart").intValue(),
          "invalid line range");
      optionalText(issue, "suggestedFix");
    }
    array(root, "droppedStaticFindings", false);
    for (var dropped : root.path("droppedStaticFindings")) {
      object(dropped, Set.of("ruleId", "filePath", "lineStart", "reason"));
      text(dropped, "ruleId", true);
      text(dropped, "reason", true);
      optionalText(dropped, "filePath");
      if (dropped.has("lineStart")) positiveLine(dropped, "lineStart");
    }
  }

  public static void prReview(JsonNode root) {
    object(root, Set.of("verdict", "summary", "comments"));
    enumeration(root, "verdict", Set.of("APPROVE", "REQUEST_CHANGES", "COMMENT"));
    text(root, "summary", false);
    array(root, "comments", false);
    for (var comment : root.path("comments")) {
      object(comment, Set.of("filePath", "lineNumber", "side", "category", "severity", "body"));
      text(comment, "filePath", true);
      text(comment, "body", true);
      positiveLine(comment, "lineNumber");
      enumeration(comment, "side", Set.of("LEFT", "RIGHT"));
      optionalText(comment, "category");
      if (comment.has("severity"))
        enumeration(comment, "severity", Set.of("CRITICAL", "MAJOR", "MINOR", "INFO"));
    }
  }

  private static void object(JsonNode node, Set<String> fields) {
    require(node != null && node.isObject(), "expected review object");
    node.fieldNames()
        .forEachRemaining(name -> require(fields.contains(name), "unexpected review field"));
  }

  private static void text(JsonNode node, String key, boolean nonblank) {
    require(
        node.path(key).isTextual() && (!nonblank || !node.path(key).textValue().isBlank()),
        "invalid " + key);
  }

  private static void optionalText(JsonNode node, String key) {
    if (node.has(key)) text(node, key, false);
  }

  private static void array(JsonNode node, String key, boolean required) {
    require((!required && !node.has(key)) || node.path(key).isArray(), "invalid " + key);
  }

  private static void positiveLine(JsonNode node, String key) {
    var value = node.path(key);
    require(
        value.isIntegralNumber() && value.canConvertToInt() && value.intValue() > 0,
        "invalid " + key);
  }

  private static void enumeration(JsonNode node, String key, Set<String> allowed) {
    require(
        node.path(key).isTextual() && allowed.contains(node.path(key).textValue()),
        "invalid " + key);
  }

  private static void require(boolean valid, String message) {
    if (!valid) throw new IllegalArgumentException(message);
  }
}
