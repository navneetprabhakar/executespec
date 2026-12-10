package com.navneet.executespec.reviewjob;

import java.util.List;
import java.util.Map;

/** Immutable source coordinates established by the evidence producer, never by model output. */
public record ReviewEvidenceScope(Map<Anchor, List<LineRange>> ranges) {
  public ReviewEvidenceScope {
    ranges =
        ranges.entrySet().stream()
            .collect(
                java.util.stream.Collectors.toUnmodifiableMap(
                    Map.Entry::getKey, e -> List.copyOf(e.getValue())));
  }

  public record Anchor(String path, String side) {}

  public record LineRange(int first, int last) {
    public LineRange {
      if (first < 1 || last < first) throw new IllegalArgumentException("invalid evidence range");
    }

    boolean contains(int start, int end) {
      return first <= start && start <= end && end <= last;
    }
  }

  public void require(String path, String side, int first, int last) {
    if (ranges.getOrDefault(new Anchor(path, side), List.of()).stream()
        .noneMatch(range -> range.contains(first, last)))
      throw new IllegalArgumentException("review reference is outside disclosed evidence");
  }
}
