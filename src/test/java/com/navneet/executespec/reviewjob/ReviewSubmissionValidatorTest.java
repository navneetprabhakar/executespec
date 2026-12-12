package com.navneet.executespec.reviewjob;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ReviewSubmissionValidatorTest {
  private final ObjectMapper json = new ObjectMapper();

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{}",
        "null",
        "[]",
        "{\"summary\":\"ok\"}",
        "{\"summary\":1,\"issues\":[]}",
        "{\"summary\":\"ok\",\"issues\":null}"
      })
  void incompleteCodeReviewCannotBecomeEmptySuccess(String body) throws Exception {
    var root = json.readTree(body);
    assertThatThrownBy(() -> ReviewSubmissionValidator.codeReview(root))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{}",
        "null",
        "[]",
        "{\"verdict\":\"APPROVE\"}",
        "{\"summary\":\"ok\"}",
        "{\"verdict\":\"APPROVE\",\"summary\":\"ok\",\"comments\":[{}]}"
      })
  void incompletePrReviewCannotBecomeEmptySuccess(String body) throws Exception {
    var root = json.readTree(body);
    assertThatThrownBy(() -> ReviewSubmissionValidator.prReview(root))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void existingOptionalFieldsRemainOptional() throws Exception {
    ReviewSubmissionValidator.codeReview(
        json.readTree("{\"summary\":\"No issues reported\",\"issues\":[]}"));
    ReviewSubmissionValidator.prReview(
        json.readTree("{\"verdict\":\"COMMENT\",\"summary\":\"Available evidence reviewed\"}"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"0", "-1", "1.5", "2147483648", "\"1\"", "null"})
  void invalidLineCoordinatesAreNotSilentlyCoerced(String coordinate) throws Exception {
    var root =
        json.readTree(
            "{\"verdict\":\"COMMENT\",\"summary\":\"Review\",\"comments\":[{\"filePath\":\"A.java\",\"lineNumber\":"
                + coordinate
                + ",\"side\":\"RIGHT\",\"body\":\"Synthetic finding\"}]}");
    assertThatThrownBy(() -> ReviewSubmissionValidator.prReview(root))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
