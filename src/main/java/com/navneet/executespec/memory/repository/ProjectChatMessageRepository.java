package com.navneet.executespec.memory.repository;

import java.util.List;

import com.navneet.executespec.memory.entity.ProjectChatMessage;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface ProjectChatMessageRepository extends JpaRepository<ProjectChatMessage, String> {
  @Query(
      "SELECT m FROM ProjectChatMessage m WHERE m.projectId=:projectId AND m.compactedBy IS NULL"
          + " ORDER BY m.createdAt ASC,m.id ASC")
  List<ProjectChatMessage> findByProjectIdOrderByCreatedAtAsc(@Param("projectId") String projectId);

  @Query("SELECT MAX(m.createdAt) FROM ProjectChatMessage m WHERE m.projectId=:projectId")
  java.time.Instant latestCreatedAt(@Param("projectId") String projectId);

  @Modifying
  @Query(
      "UPDATE ProjectChatMessage m SET m.compactedBy=:summaryId WHERE m.projectId=:projectId AND"
          + " m.id IN :ids AND m.compactedBy IS NULL")
  int markCompacted(
      @Param("projectId") String projectId,
      @Param("ids") List<String> ids,
      @Param("summaryId") String summaryId);

  @Modifying
  @Transactional
  @Query("DELETE FROM ProjectChatMessage m WHERE m.projectId = :projectId")
  int deleteByProjectId(@Param("projectId") String projectId);
}
