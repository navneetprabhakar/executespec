package com.navneet.executespec.state.repository;

import java.util.UUID;

import com.navneet.executespec.state.entity.PipelineRun;

import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.NoRepositoryBean;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

/** Metadata-only updates cannot merge a detached lifecycle snapshot back over cancellation. */
@NoRepositoryBean
public interface PipelineRunMetadataQueries extends Repository<PipelineRun, String> {
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Transactional
  @Query(
      value =
          """
UPDATE pipeline_run SET chat_history_json=cast(
  coalesce(cast(nullif(chat_history_json,'') as jsonb),'[]'::jsonb)
    || jsonb_build_array(jsonb_build_object('role',cast(:role as text),'content',cast(:body as text))) as text),
  chat_message_count=chat_message_count+1
WHERE run_id=:id AND (chat_turn_id IS NULL OR chat_turn_until <= clock_timestamp())
""",
      nativeQuery = true)
  int appendChatMessage(
      @Param("id") String id, @Param("role") String role, @Param("body") String body);

  @Modifying
  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
  @Query(
      value =
          """
UPDATE pipeline_run SET chat_turn_id=:token, chat_turn_until=clock_timestamp()+interval '15 minutes'
WHERE run_id=:id AND status=:status AND status IN ('COMPLETE','FAILED','PARTIAL','CANCELLED')
  AND chat_history_json IS NOT DISTINCT FROM cast(:prior as text)
  AND (chat_turn_id IS NULL OR chat_turn_until <= clock_timestamp())
""",
      nativeQuery = true)
  int reserveChat(
      @Param("id") String id,
      @Param("status") String status,
      @Param("prior") String prior,
      @Param("token") UUID token);

  @Modifying
  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
  @Query(
      value =
          """
UPDATE pipeline_run SET chat_history_json=:history, chat_message_count=:count,
  chat_turn_id=NULL, chat_turn_until=NULL
WHERE run_id=:id AND status=:status AND chat_turn_id=:token AND chat_turn_until > clock_timestamp()
  AND chat_history_json IS NOT DISTINCT FROM cast(:prior as text)
""",
      nativeQuery = true)
  int finishChat(
      @Param("id") String id,
      @Param("status") String status,
      @Param("prior") String prior,
      @Param("token") UUID token,
      @Param("history") String history,
      @Param("count") int count);

  @Modifying
  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
  @Query(
      value =
          "UPDATE pipeline_run SET chat_turn_id=NULL,chat_turn_until=NULL WHERE run_id=:id AND"
              + " chat_turn_id=:token",
      nativeQuery = true)
  int releaseChat(@Param("id") String id, @Param("token") UUID token);

  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Transactional
  @Query(
      "UPDATE PipelineRun r SET r.brownfieldHttpBaselineDigest=:digest,"
          + " r.brownfieldHttpBaselineJson=:json, r.brownfieldHttpCurrentDigest=:digest,"
          + " r.brownfieldHttpCompatibilityStatus='BASELINE' WHERE r.runId=:runId AND"
          + " r.brownfieldHttpBaselineDigest IS NULL AND r.brownfieldHttpBaselineJson IS NULL")
  int bindHttpBaselineIfAbsent(
      @Param("runId") String runId, @Param("digest") String digest, @Param("json") String json);

  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Transactional
  @Query(
      "UPDATE PipelineRun r SET r.brownfieldHttpCurrentDigest=:current,"
          + " r.brownfieldHttpCompatibilityStatus=:status, r.brownfieldHttpCompatibilityJson=:json"
          + " WHERE r.runId=:runId AND r.brownfieldHttpBaselineDigest=:baseline")
  int updateHttpComparison(
      @Param("runId") String runId,
      @Param("baseline") String baseline,
      @Param("current") String current,
      @Param("status") String status,
      @Param("json") String json);

  @Modifying
  @Transactional
  @Query(
      "UPDATE PipelineRun r SET r.planJson = COALESCE(:plan, r.planJson),"
          + " r.planRequirementsJson = COALESCE(:requirements, r.planRequirementsJson)"
          + " WHERE r.runId = :runId AND r.planVersion = :version AND r.status = :status"
          + " AND r.status NOT IN ('CANCELLED','ABORTED','COMPLETE','FAILED','PARTIAL','PAUSED')")
  int updatePlanMetadata(
      @Param("runId") String runId,
      @Param("version") int version,
      @Param("status") String status,
      @Param("plan") String plan,
      @Param("requirements") String requirements);

  @Modifying
  @Transactional
  @Query(
      "UPDATE PipelineRun r SET r.reviewJson = :json WHERE r.runId = :runId AND r.reviewAttemptId"
          + " IS NOT DISTINCT FROM :attempt AND r.status NOT IN ('CANCELLED','ABORTED','PAUSED')")
  int updateReviewMetadata(
      @Param("runId") String runId, @Param("attempt") UUID attempt, @Param("json") String json);

  @Modifying
  @Transactional
  @Query(
      "UPDATE PipelineRun r SET r.workspacePath = :path WHERE r.runId = :runId"
          + " AND r.status NOT IN ('CANCELLED','ABORTED','COMPLETE','FAILED','PARTIAL','PAUSED')")
  int updateWorkspaceMetadata(@Param("runId") String runId, @Param("path") String path);

  @Modifying
  @Transactional
  @Query(
      "UPDATE PipelineRun r SET r.runTitle = :title WHERE r.runId = :runId"
          + " AND r.status NOT IN ('CANCELLED','ABORTED','COMPLETE','FAILED','PARTIAL','PAUSED')")
  int updateTitleMetadata(@Param("runId") String runId, @Param("title") String title);
}
