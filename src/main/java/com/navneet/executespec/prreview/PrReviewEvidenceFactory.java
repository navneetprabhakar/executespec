package com.navneet.executespec.prreview;

import java.util.*;
import java.util.regex.Pattern;

import com.navneet.executespec.reviewjob.ReviewEvidenceScope;

/** Indexes only complete unified-diff hunks from the exact payload disclosed to the model. */
final class PrReviewEvidenceFactory {
  private static final Pattern HUNK =
      Pattern.compile("^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@.*$");

  private PrReviewEvidenceFactory() {}

  static ReviewEvidenceScope fromDiff(String diff) {
    Map<ReviewEvidenceScope.Anchor, List<ReviewEvidenceScope.LineRange>> ranges = new HashMap<>();
    String oldPath = null, newPath = null;
    long left = 0, right = 0, leftRemaining = 0, rightRemaining = 0;
    boolean active = false;
    List<Line> pending = new ArrayList<>();
    for (String line : (diff == null ? "" : diff).split("\n", -1)) {
      if (line.startsWith("diff --git ")) {
        oldPath = null;
        newPath = null;
        active = false;
        pending.clear();
      } else if (active) {
        if (line.startsWith("\\ No newline at end of file")) continue;
        if (line.isEmpty()) {
          active = false;
          pending.clear();
          continue;
        }
        char prefix = line.charAt(0);
        if ((prefix == ' ' || prefix == '-') && leftRemaining > 0) {
          pending.add(new Line("LEFT", (int) left++));
          leftRemaining--;
        } else if (prefix != '+') {
          active = false;
          pending.clear();
          continue;
        }
        if ((prefix == ' ' || prefix == '+') && rightRemaining > 0) {
          pending.add(new Line("RIGHT", (int) right++));
          rightRemaining--;
        } else if (prefix != '-') {
          active = false;
          pending.clear();
          continue;
        }
        if (leftRemaining == 0 && rightRemaining == 0) {
          for (var coordinate : pending) {
            String path = coordinate.side().equals("LEFT") ? oldPath : newPath;
            add(ranges, path, coordinate);
            // GitHub addresses rename comments by the current file path, including LEFT anchors.
            if (coordinate.side().equals("LEFT")
                && newPath != null
                && !Objects.equals(path, newPath)) add(ranges, newPath, coordinate);
          }
          active = false;
          pending.clear();
        }
      } else if (line.startsWith("--- ")) {
        oldPath = path(line.substring(4), "a/");
        newPath = null;
      } else if (line.startsWith("+++ ")) {
        newPath = path(line.substring(4), "b/");
      } else {
        var hunk = HUNK.matcher(line);
        if (!hunk.matches()) continue;
        try {
          left = Long.parseLong(hunk.group(1));
          right = Long.parseLong(hunk.group(3));
          leftRemaining = hunk.group(2) == null ? 1 : Long.parseLong(hunk.group(2));
          rightRemaining = hunk.group(4) == null ? 1 : Long.parseLong(hunk.group(4));
          active =
              left >= 0
                  && right >= 0
                  && leftRemaining >= 0
                  && rightRemaining >= 0
                  && left <= Integer.MAX_VALUE - leftRemaining
                  && right <= Integer.MAX_VALUE - rightRemaining
                  && (leftRemaining == 0 || left > 0)
                  && (rightRemaining == 0 || right > 0);
        } catch (NumberFormatException invalid) {
          active = false;
        }
        pending.clear();
      }
    }
    return new ReviewEvidenceScope(ranges);
  }

  static void validate(String diff, PrReviewAgent.AgentReview result) {
    var scope = fromDiff(diff);
    for (var comment : result.comments())
      scope.require(comment.filePath(), comment.side(), comment.lineNumber(), comment.lineNumber());
  }

  private static String path(String raw, String prefix) {
    if (raw.startsWith("\"")) raw = unquote(raw);
    else if (raw.indexOf('\t') >= 0) return null;
    if (raw == null || !raw.startsWith(prefix)) return null;
    String path = raw.substring(prefix.length());
    if (path.isBlank() || path.startsWith("/") || Arrays.asList(path.split("/", -1)).contains(".."))
      return null;
    return path;
  }

  private static String unquote(String raw) {
    if (raw.length() < 2 || !raw.endsWith("\"")) return null;
    var bytes = new java.io.ByteArrayOutputStream();
    for (int i = 1; i < raw.length() - 1; i++) {
      char c = raw.charAt(i);
      if (c != '\\') {
        if (c == '"') return null;
        int codePoint = raw.codePointAt(i);
        bytes.writeBytes(
            new String(Character.toChars(codePoint))
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        i += Character.charCount(codePoint) - 1;
        continue;
      }
      if (++i >= raw.length() - 1) return null;
      char escape = raw.charAt(i);
      if (escape >= '0' && escape <= '7') {
        if (i + 2 >= raw.length() - 1) return null;
        String octal = raw.substring(i, i + 3);
        if (!octal.matches("[0-7]{3}")) return null;
        int value = Integer.parseInt(octal, 8);
        if (value > 255 || value == 0) return null;
        bytes.write(value);
        i += 2;
      } else {
        int value =
            switch (escape) {
              case '\\' -> '\\';
              case '"' -> '"';
              case 't' -> '\t';
              case 'n' -> '\n';
              case 'r' -> '\r';
              case 'b' -> '\b';
              case 'f' -> '\f';
              case 'a' -> 7;
              case 'v' -> 11;
              default -> -1;
            };
        if (value < 0) return null;
        bytes.write(value);
      }
    }
    try {
      return java.nio.charset.StandardCharsets.UTF_8
          .newDecoder()
          .decode(java.nio.ByteBuffer.wrap(bytes.toByteArray()))
          .toString();
    } catch (java.nio.charset.CharacterCodingException invalid) {
      return null;
    }
  }

  private record Line(String side, int number) {}

  private static void add(
      Map<ReviewEvidenceScope.Anchor, List<ReviewEvidenceScope.LineRange>> ranges,
      String path,
      Line line) {
    if (path != null)
      ranges
          .computeIfAbsent(
              new ReviewEvidenceScope.Anchor(path, line.side()), k -> new ArrayList<>())
          .add(new ReviewEvidenceScope.LineRange(line.number(), line.number()));
  }
}
