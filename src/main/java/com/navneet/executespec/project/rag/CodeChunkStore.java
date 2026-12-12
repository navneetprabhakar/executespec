package com.navneet.executespec.project.rag;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

/**
 * JDBC bridge for {@code project_code_chunk} (V223) — the SOURCE-code corpus for project-chat
 * semantic search ({@code search_code}). Separate from {@link ChunkStore} (uploaded-doc corpus) so
 * the two never pollute each other's nearest-neighbour results.
 *
 * <p>Inserts + cosine-distance queries go through plain SQL because Hibernate has no first-class
 * support for the pgvector {@code vector} column. Per-file SHA is tracked so {@code
 * CodeIndexingService} can reindex incrementally — only files whose content changed get
 * re-embedded.
 */
@Component
@RequiredArgsConstructor
public class CodeChunkStore {

  public record RetrievedCodeChunk(
      String repoId,
      String repoFullName,
      String filePath,
      int chunkIndex,
      String content,
      int tokenCount,
      double distance) {}

  private final JdbcTemplate jdbc;

  @Value("${project.rag.embedding.max-cosine-distance:0.55}")
  private double maxCosineDistance = 0.55;

  /** Raised when a stale/expired index worker attempts to publish after losing its DB fence. */
  public static final class LeaseLostException extends RuntimeException {
    public LeaseLostException() {
      super("code-index lease is no longer current");
    }
  }

  /**
   * Atomically replace all chunks for one file, guarded by the current lease owner + fencing token.
   * A stale JVM cannot delete a newer worker's chunks or publish after lease expiry.
   */
  @Transactional
  public void replaceFileChunks(
      CodeIndexStateStore.Lease lease,
      String repoFullName,
      String filePath,
      String fileSha,
      List<ChunkingService.Chunk> chunks,
      List<float[]> embeddings) {
    if (chunks.size() != embeddings.size()) {
      throw new IllegalArgumentException("chunks/embeddings size mismatch");
    }
    assertLease(lease);
    jdbc.update(
        "DELETE FROM project_code_chunk c WHERE c.project_id=? AND c.repo_id=? AND c.file_path=?"
            + " AND EXISTS (SELECT 1 FROM project_code_index_state s WHERE s.project_id=?"
            + " AND s.repo_id=? AND s.status='INDEXING' AND s.lease_owner=? AND s.lease_token=?"
            + " AND s.lease_expires_at>clock_timestamp())",
        lease.projectId(),
        lease.repoId().toString(),
        filePath,
        lease.projectId(),
        lease.repoId(),
        lease.owner(),
        lease.fencingToken());
    for (int i = 0; i < chunks.size(); i++) {
      ChunkingService.Chunk c = chunks.get(i);
      int inserted =
          jdbc.update(
              "INSERT INTO project_code_chunk(id, project_id, repo_id, repo_full_name, file_path,"
                  + " file_sha, chunk_index, content, token_count, embedding) SELECT ?, ?, ?, ?, ?,"
                  + " ?, ?, ?, ?, ?::vector WHERE EXISTS (SELECT 1 FROM project_code_index_state"
                  + " WHERE project_id=? AND repo_id=? AND status='INDEXING' AND lease_owner=? AND"
                  + " lease_token=? AND lease_expires_at>clock_timestamp())",
              UUID.randomUUID().toString(),
              lease.projectId(),
              lease.repoId().toString(),
              repoFullName,
              filePath,
              fileSha,
              c.index(),
              c.content(),
              c.tokenCount(),
              toVectorLiteral(embeddings.get(i)),
              lease.projectId(),
              lease.repoId(),
              lease.owner(),
              lease.fencingToken());
      if (inserted != 1) throw new LeaseLostException();
    }
    assertLease(lease);
  }

  /**
   * Nearest code chunks across the project, optionally narrowed to one repo.
   *
   * <p>The configured cosine-distance ceiling is applied here, exactly as it is for the document
   * corpus: without it an off-topic query still returns k confident-looking snippets, and the
   * caller has no signal that the lexical {@code search_repo_files} path is the honest fallback.
   */
  public List<RetrievedCodeChunk> nearest(String projectId, String repoId, float[] query, int k) {
    return nearest(projectId, repoId, query, k, maxCosineDistance);
  }

  public List<RetrievedCodeChunk> nearest(
      String projectId, String repoId, float[] query, int k, double maxDistance) {
    return nearestBound(projectId, repoId, query, k, maxDistance, null);
  }

  public record Generation(String projectId, String repoId, String sha, long token) {}

  public java.util.Optional<Generation> readyGeneration(
      String projectId, String repoId, String sha) {
    return jdbc
        .query(
            """
SELECT lease_token FROM project_code_index_state
WHERE project_id=? AND repo_id::text=? AND status='READY' AND source_sha=? AND coverage_percent=100
""",
            (rs, n) -> new Generation(projectId, repoId, sha, rs.getLong(1)),
            projectId,
            repoId,
            sha)
        .stream()
        .findFirst();
  }

  public List<RetrievedCodeChunk> nearest(Generation generation, float[] query, int k) {
    return nearestBound(
        generation.projectId(), generation.repoId(), query, k, maxCosineDistance, generation);
  }

  private List<RetrievedCodeChunk> nearestBound(
      String projectId,
      String repoId,
      float[] query,
      int k,
      double maxDistance,
      Generation generation) {
    double ceiling = Math.max(0.0, Math.min(2.0, maxDistance));
    return rawNearest(projectId, repoId, query, k, generation).stream()
        .filter(hit -> Double.isFinite(hit.distance()) && hit.distance() <= ceiling)
        .toList();
  }

  private List<RetrievedCodeChunk> rawNearest(
      String projectId, String repoId, float[] query, int k, Generation generation) {
    StringBuilder sql =
        new StringBuilder(
            "SELECT repo_id, repo_full_name, file_path, chunk_index, content, token_count,"
                + " embedding <=> ?::vector AS distance FROM project_code_chunk WHERE project_id ="
                + " ?");
    List<Object> params = new ArrayList<>();
    params.add(toVectorLiteral(query));
    params.add(projectId);
    if (repoId != null && !repoId.isBlank()) {
      sql.append(" AND repo_id = ?");
      params.add(repoId);
    }
    // One MVCC snapshot binds visible chunks to a completed generation.
    sql.append(
        " AND EXISTS (SELECT FROM project_code_index_state s WHERE"
            + " s.project_id=project_code_chunk.project_id AND"
            + " s.repo_id::text=project_code_chunk.repo_id AND s.status='READY' AND"
            + " s.coverage_percent=100");
    if (generation != null) {
      sql.append(" AND s.source_sha=? AND s.lease_token=?");
      params.add(generation.sha());
      params.add(generation.token());
    }
    sql.append(") ORDER BY distance ASC LIMIT ?");
    params.add(k);
    return jdbc.query(
        sql.toString(),
        (rs, rowNum) ->
            new RetrievedCodeChunk(
                rs.getString("repo_id"),
                rs.getString("repo_full_name"),
                rs.getString("file_path"),
                rs.getInt("chunk_index"),
                rs.getString("content"),
                rs.getInt("token_count"),
                rs.getDouble("distance")),
        params.toArray());
  }

  /** Map of {@code file_path → file_sha} already indexed for a repo (for incremental reindex). */
  public Map<String, String> indexedFileShas(String projectId, String repoId) {
    Map<String, String> out = new HashMap<>();
    jdbc.query(
        "SELECT DISTINCT file_path, file_sha FROM project_code_chunk WHERE project_id=? AND"
            + " repo_id=?",
        (java.sql.ResultSet rs) -> {
          out.put(rs.getString("file_path"), rs.getString("file_sha"));
        },
        projectId,
        repoId);
    return out;
  }

  /** Delete one removed/no-longer-indexable file under the same fencing contract. */
  @Transactional
  public boolean deleteFile(CodeIndexStateStore.Lease lease, String filePath) {
    assertLease(lease);
    int deleted =
        jdbc.update(
            "DELETE FROM project_code_chunk c WHERE c.project_id=? AND c.repo_id=? AND"
                + " c.file_path=? AND EXISTS (SELECT 1 FROM project_code_index_state s WHERE"
                + " s.project_id=? AND s.repo_id=? AND s.status='INDEXING' AND s.lease_owner=? AND"
                + " s.lease_token=? AND s.lease_expires_at>clock_timestamp())",
            lease.projectId(),
            lease.repoId().toString(),
            filePath,
            lease.projectId(),
            lease.repoId(),
            lease.owner(),
            lease.fencingToken());
    assertLease(lease);
    return deleted > 0;
  }

  public int countChunks(String projectId, String repoId) {
    Integer n =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM project_code_chunk WHERE project_id=? AND repo_id=?",
            Integer.class,
            projectId,
            repoId);
    return n == null ? 0 : n;
  }

  public boolean hasAnyForRepo(String projectId, String repoId) {
    Integer n =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM project_code_chunk WHERE project_id=? AND repo_id=?",
            Integer.class,
            projectId,
            repoId);
    return n != null && n > 0;
  }

  private void assertLease(CodeIndexStateStore.Lease lease) {
    Integer current =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM (SELECT 1 FROM project_code_index_state WHERE project_id=? AND"
                + " repo_id=? AND status='INDEXING' AND lease_owner=? AND lease_token=? AND"
                + " lease_expires_at>clock_timestamp() AND source_sha=? FOR UPDATE) locked",
            Integer.class,
            lease.projectId(),
            lease.repoId(),
            lease.owner(),
            lease.fencingToken(),
            lease.sourceSha());
    if (current == null || current != 1) throw new LeaseLostException();
  }

  private static String toVectorLiteral(float[] v) {
    StringBuilder sb = new StringBuilder("[");
    for (int i = 0; i < v.length; i++) {
      if (i > 0) sb.append(',');
      sb.append(v[i]);
    }
    return sb.append(']').toString();
  }
}
