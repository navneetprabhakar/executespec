package com.navneet.executespec.prreview;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;

class PrReviewEvidenceFactoryTest {
  private static final String DIFF =
      "diff --git a/A.java b/B.java\n"
          + "--- a/A.java\n"
          + "+++ b/B.java\n"
          + "@@ -10,2 +20,2 @@\n"
          + "-old\n"
          + "+new\n"
          + " context\n";

  @Test
  void renamedFilesKeepSeparateLeftAndRightCoordinates() {
    var scope = PrReviewEvidenceFactory.fromDiff(DIFF);
    scope.require("A.java", "LEFT", 10, 10);
    scope.require("B.java", "LEFT", 10, 10);
    scope.require("B.java", "RIGHT", 20, 20);
    scope.require("B.java", "RIGHT", 21, 21);
    assertThatThrownBy(() -> scope.require("A.java", "RIGHT", 20, 20))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> scope.require("B.java", "RIGHT", 10, 10))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> scope.require("B.java", "RIGHT", 22, 22))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void truncatedHunkDoesNotEstablishAuthorityButEarlierCompleteHunksRemain() {
    var scope = PrReviewEvidenceFactory.fromDiff(DIFF + "@@ -50,2 +60,2 @@\n context\n");
    scope.require("B.java", "RIGHT", 20, 20);
    assertThatThrownBy(() -> scope.require("B.java", "RIGHT", 60, 60))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void deletedFilesOnlyEstablishLeftAnchors() {
    var scope =
        PrReviewEvidenceFactory.fromDiff(
            "diff --git a/A.java b/A.java\n--- a/A.java\n+++ /dev/null\n@@ -1 +0,0 @@\n-deleted\n");
    scope.require("A.java", "LEFT", 1, 1);
    assertThatThrownBy(() -> scope.require("A.java", "RIGHT", 1, 1))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void addedFilesOnlyEstablishRightAnchors() {
    var scope =
        PrReviewEvidenceFactory.fromDiff(
            "diff --git a/A.java b/A.java\n--- /dev/null\n+++ b/A.java\n@@ -0,0 +1 @@\n+added\n");
    scope.require("A.java", "RIGHT", 1, 1);
  }

  @Test
  void contentThatLooksLikeAHeaderDoesNotChangeFileAuthority() {
    var scope =
        PrReviewEvidenceFactory.fromDiff(
            "diff --git a/A.java b/A.java\n"
                + "--- a/A.java\n"
                + "+++ b/A.java\n"
                + "@@ -1 +1 @@\n"
                + "--- a/other.java\n"
                + "+++ b/other.java\n");
    scope.require("A.java", "LEFT", 1, 1);
    scope.require("A.java", "RIGHT", 1, 1);
    assertThatThrownBy(() -> scope.require("other.java", "RIGHT", 1, 1))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void quotedPathsAreDecodedAndMalformedHunksAreNotGuessed() {
    assertThat(PrReviewEvidenceFactory.fromDiff("@@ -99999999999999999999 +1 @@\n+x").ranges())
        .isEmpty();
    var quoted =
        PrReviewEvidenceFactory.fromDiff(
            "diff --git a/A b/A\n--- \"a/A\"\n+++ \"b/A\"\n@@ -1 +1 @@\n x\n");
    quoted.require("A", "RIGHT", 1, 1);
  }

  @Test
  void gitOctalUtf8PathsResolveWithoutGuessing() {
    String path = "\"a/\\303\\251.java\"";
    String diff =
        "diff --git a/file b/file\n--- "
            + path
            + "\n+++ "
            + path.replace("a/", "b/")
            + "\n@@ -1 +1 @@\n context\n";
    PrReviewEvidenceFactory.fromDiff(diff).require("é.java", "RIGHT", 1, 1);
    assertThat(PrReviewEvidenceFactory.fromDiff(diff.replace("303", "777")).ranges()).isEmpty();
  }
}
