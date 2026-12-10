package com.navneet.executespec.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

class NativeUsageEvidenceTest {
  @Test
  void presenceRequiresBothExplicitNonnegativeBoundedIntegerCounters() throws Exception {
    var mapper = new ObjectMapper();
    for (String value :
        new String[] {
          "{}",
          "{\"in\":0}",
          "{\"in\":null,\"out\":0}",
          "{\"in\":\"0\",\"out\":0}",
          "{\"in\":-1,\"out\":0}",
          "{\"in\":4294967296,\"out\":0}",
          "{\"in\":1.5,\"out\":0}"
        }) {
      assertThat(NativeUsageEvidence.reported(mapper.readTree(value), "in", "out")).isZero();
    }
    assertThat(NativeUsageEvidence.reported(mapper.readTree("{\"in\":0,\"out\":0}"), "in", "out"))
        .isEqualTo(1);
    assertThat(NativeUsageEvidence.reported(mapper.readTree("{\"in\":10,\"out\":20}"), "in", "out"))
        .isEqualTo(1);
  }
}
