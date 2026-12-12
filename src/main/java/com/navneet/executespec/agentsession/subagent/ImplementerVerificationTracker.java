package com.navneet.executespec.agentsession.subagent;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.ObjectMapper;

/** Per-turn execution evidence; transport success alone is not build/test success. */
final class ImplementerVerificationTracker {
  private static final ObjectMapper JSON = new ObjectMapper();

  private record Invocation(String tool, long mutationEpoch) {}

  private final Map<String, Invocation> calls = new HashMap<>();
  private final Set<String> pendingWrites = new HashSet<>();
  private long mutationEpoch;
  private boolean mutationSucceeded;
  private boolean verified;
  private String latestVerification;

  void called(String tool, String id) {
    if (isWrite(tool)) {
      mutationEpoch++;
      verified = false;
      pendingWrites.add(id);
    } else if (isVerification(tool)) {
      latestVerification = id;
      verified = false;
    }
    calls.put(id, new Invocation(tool, mutationEpoch));
  }

  void returned(String id, String resultJson) {
    Invocation call = calls.remove(id);
    if (call == null) return;
    pendingWrites.remove(id);
    try {
      var envelope = JSON.readTree(resultJson == null ? "{}" : resultJson);
      if (!envelope.path("ok").isBoolean() || !envelope.path("ok").booleanValue()) return;
      if (isWrite(call.tool())) {
        mutationSucceeded = true;
        return;
      }
      if ((!isVerification(call.tool()) || !java.util.Objects.equals(id, latestVerification))
          || call.mutationEpoch() != mutationEpoch
          || !pendingWrites.isEmpty()) return;
      String content = envelope.path("content").asText("");
      if ("buildProject".equals(call.tool())) {
        // Parse only the fixed header, before untrusted command output. Multiline header values
        // cannot be used as verification evidence. No-op/unavailable builds never qualify.
        verified =
            content.matches(
                "(?s)\\Acommand=[^\\r"
                    + "\\n"
                    + "]*\\n"
                    + "cwd=[^\\r"
                    + "\\n"
                    + "]*\\n"
                    + "source=[^\\r"
                    + "\\n"
                    + "]*\\n"
                    + "smokeSignal=EXECUTED\\n"
                    + "noOp=false\\n"
                    + "exit=0\\n"
                    + "output:\\n"
                    + ".*");
      } else {
        var evidence = JSON.readTree(content);
        verified =
            evidence.path("available").asBoolean(false)
                && evidence.path("verified").asBoolean(false)
                && evidence.path("passed").isIntegralNumber()
                && evidence.path("passed").asInt() > 0
                && evidence.path("failed").isIntegralNumber()
                && evidence.path("failed").asInt() == 0
                && evidence.path("errors").isIntegralNumber()
                && evidence.path("errors").asInt() == 0;
      }
    } catch (Exception malformed) {
      // Missing/malformed receipts never certify a mutation or verification.
    }
  }

  boolean mutationSucceeded() {
    return mutationSucceeded;
  }

  boolean verified() {
    return verified && pendingWrites.isEmpty();
  }

  private static boolean isWrite(String tool) {
    return "writeFile".equals(tool) || "editFile".equals(tool);
  }

  private static boolean isVerification(String tool) {
    return "buildProject".equals(tool) || "runWorkspaceTests".equals(tool);
  }
}
