package com.navneet.executespec.activity;

import java.util.function.BiConsumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.navneet.executespec.integration.PlanGateDecisionCommitted;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import lombok.extern.slf4j.Slf4j;

@Component
@Slf4j
public class PlanActivityDelivery {
  private final JdbcTemplate jdbc;
  private final ObjectMapper mapper;
  private final TransactionTemplate tx;

  public PlanActivityDelivery(
      JdbcTemplate jdbc, ObjectMapper mapper, PlatformTransactionManager manager) {
    this.jdbc = jdbc;
    this.mapper = mapper;
    tx = new TransactionTemplate(manager);
    tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  private record Key(String run, String surface) {}

  public void drain(
      String runId, BiConsumer<PlanGateDecisionCommitted, ActivityEventType.Surface> write) {
    var keys =
        jdbc.query(
            "select run_id,surface from plan_activity_delivery where retry_at<=now() and (cast(? as"
                + " text) is null or run_id=?) order by retry_at limit 64",
            (rs, i) -> new Key(rs.getString(1), rs.getString(2)),
            runId,
            runId);
    for (var key : keys) {
      try {
        tx.executeWithoutResult(
            status -> {
              // Consuming a row and appending that surface commit together, even across replicas.
              var payload =
                  jdbc.queryForList(
                      "delete from plan_activity_delivery where run_id=? and surface=? and"
                          + " retry_at<=now() returning payload::text",
                      String.class,
                      key.run(),
                      key.surface());
              if (payload.isEmpty()) return;
              try {
                write.accept(
                    mapper.readValue(payload.getFirst(), PlanGateDecisionCommitted.class),
                    ActivityEventType.Surface.valueOf(key.surface()));
              } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException(e);
              }
            });
      } catch (RuntimeException ex) {
        log.warn("Plan activity {} pending ({})", key.surface(), ex.getClass().getSimpleName());
        tx.executeWithoutResult(
            status ->
                jdbc.update(
                    "update plan_activity_delivery set retry_at=now()+interval '1 minute' where"
                        + " run_id=? and surface=?",
                    key.run(),
                    key.surface()));
      }
    }
  }
}
