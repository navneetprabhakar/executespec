package com.navneet.executespec.state.repository;

import java.time.Instant;

import com.navneet.executespec.state.entity.IntegrationEventLog;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

public interface IntegrationEventLogRepository extends JpaRepository<IntegrationEventLog, Long> {

  java.util.Optional<IntegrationEventLog> findBySourceTypeAndEventId(
      String sourceType, String eventId);

  boolean existsBySourceTypeAndEventId(String sourceType, String eventId);

  @Transactional
  @Modifying
  @Query(
      "DELETE FROM IntegrationEventLog e WHERE e.createdAt < :cutoff and not exists (select 1 from"
          + " PipelineRun r where r.runId=e.runId and r.status='PLANNING' and"
          + " r.executingInstance='inbound-pending')")
  int deleteByCreatedAtBefore(Instant cutoff);
}
