package com.navneet.executespec.security;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import com.navneet.executespec.security.ArtifactPublicationGuard.PublicationBlockedException;

import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;

/** Walks a receipt by object identity without consulting the mutable checkout or index. */
final class GitCommitTreeReader {
  private GitCommitTreeReader() {}

  static void scan(
      Repository repository,
      String commitId,
      String treeId,
      long maxPathBytes,
      long deadline,
      ArtifactPublicationGuard.StreamAssertion assertion)
      throws IOException {
    if (commitId == null || !ObjectId.isId(commitId))
      throw new PublicationBlockedException("INVALID_COMMIT", "(repository)");
    try (var revisions = new RevWalk(repository);
        var walk = new TreeWalk(repository)) {
      var commit = revisions.parseCommit(ObjectId.fromString(commitId));
      if (!commit.getTree().name().equals(treeId))
        throw new PublicationBlockedException("TREE_IDENTITY_MISMATCH", "(repository)");
      walk.addTree(commit.getTree());
      walk.setRecursive(true);
      long pathBytes = 0;

      while (walk.next()) {
        ArtifactPublicationGuard.assertScanWithinBudget(deadline);
        byte[] raw = walk.getRawPath();
        pathBytes += raw.length + 1L;
        if (pathBytes > maxPathBytes)
          throw new PublicationBlockedException("CANDIDATE_LIST_TOO_LARGE", "(repository)");
        String label =
            ArtifactPublicationGuard.isStrictUtf8(raw)
                ? new String(raw, StandardCharsets.UTF_8)
                : "(undecodable git path)";
        if (walk.getFileMode(0).equals(FileMode.GITLINK)) {
          assertion.assertSafe(label, InputStream.nullInputStream());
          continue;
        }
        try (var stream = repository.open(walk.getObjectId(0), Constants.OBJ_BLOB).openStream()) {
          assertion.assertSafe(label, stream);
        }
      }
    }
  }
}
