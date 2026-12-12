package com.navneet.executespec.agent;

import com.fasterxml.jackson.databind.JsonNode;

/** Preserve whether bounded Spring AI token counters came from explicit provider facts. */
final class NativeUsageEvidence {
  private NativeUsageEvidence() {}

  static int reported(JsonNode usage, String input, String output) {
    return counter(usage.path(input)) && counter(usage.path(output)) ? 1 : 0;
  }

  private static boolean counter(JsonNode value) {
    return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0;
  }
}
