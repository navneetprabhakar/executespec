package com.navneet.executespec.codereview;

import java.util.regex.Pattern;

/** Applies billing visibility to the generated footer, including reports stored before masking. */
public final class CodeReviewReportVisibility {
  private static final Pattern COST_FOOTER =
      Pattern.compile("(?m)^_Cost: \\$[^\r\n]*? · (?=(?:[0-9]+|unknown) input · )");

  private CodeReviewReportVisibility() {}

  public static String forViewer(String markdown, boolean includeCost) {
    if (markdown == null || includeCost) return markdown;
    return COST_FOOTER.matcher(markdown).replaceAll("_Cost withheld · ");
  }
}
