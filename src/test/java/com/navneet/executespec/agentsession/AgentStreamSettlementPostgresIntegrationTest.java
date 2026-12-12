package com.navneet.executespec.agentsession;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.navneet.executespec.agentsession.entity.AgentActionEvent;
import com.navneet.executespec.agentsession.entity.AgentTurn;
import com.navneet.executespec.agentsession.entity.AgentUsageLedger;
import com.navneet.executespec.agentsession.repository.AgentActionEventRepository;
import com.navneet.executespec.agentsession.repository.AgentTurnRepository;
import com.navneet.executespec.agentsession.repository.AgentUsageLedgerRepository;
import com.navneet.executespec.cost.RunCostTracker;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Real row-lock/rollback qualification with production repositories and a Spring-proxied lifecycle.
 * Uses an isolated schema and the owning migrations, not Hibernate-generated tables. Set
 * -Drepair.postgres.url/user/password for a disposable local PostgreSQL, otherwise Testcontainers.
 */
@Tag("integration")
class AgentStreamSettlementPostgresIntegrationTest {
  static AnnotationConfigApplicationContext context;
  static DataSource dataSource;
  static DriverManagerDataSource admin;
  static PostgreSQLContainer<?> container;
  static String schema;
  static JdbcTemplate jdbc;
  static TransactionTemplate transactions;
  static AgentStreamTurnLifecycle lifecycle;
  static final RunCostTracker.Snapshot COST = new RunCostTracker.Snapshot(10, 4, 3, 1, 0.012, 1, 2);

  @BeforeAll
  static void start() {
    String url = System.getProperty("repair.postgres.url");
    String user = System.getProperty("repair.postgres.user", "test");
    String password = System.getProperty("repair.postgres.password", "test");
    if (url == null) {
      container = new PostgreSQLContainer<>("postgres:16-alpine");
      container.start();
      url = container.getJdbcUrl();
      user = container.getUsername();
      password = container.getPassword();
    }
    admin = new DriverManagerDataSource(url, user, password);
    schema = "settlement_" + UUID.randomUUID().toString().replace("-", "");
    new JdbcTemplate(admin).execute("CREATE SCHEMA " + schema);
    dataSource =
        new DriverManagerDataSource(
            url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema, user, password);
    var migrations = new ResourceDatabasePopulator();
    for (String migration :
        List.of(
            "V240__agent_session_protocol.sql",
            "V246__agent_session_run_scope.sql",
            "V247__agent_action_event_action_id.sql",
            "V262__agent_event_replay_cursor.sql",
            "V356__agent_session_archive_and_transcript_integrity.sql")) {
      migrations.addScript(new ClassPathResource("db/migration/" + migration));
    }
    migrations.execute(dataSource);
    context = new AnnotationConfigApplicationContext(Config.class);
    jdbc = new JdbcTemplate(dataSource);
    transactions = new TransactionTemplate(context.getBean(JpaTransactionManager.class));
    lifecycle = context.getBean(AgentStreamTurnLifecycle.class);
  }

  @AfterAll
  static void stop() {
    if (context != null) context.close();
    if (admin != null && schema != null)
      new JdbcTemplate(admin).execute("DROP SCHEMA " + schema + " CASCADE");
    if (container != null) container.stop();
  }

  @BeforeEach
  void seed() {
    jdbc.execute(
        "TRUNCATE agent_session, agent_turn, agent_action_event, agent_usage_ledger CASCADE");
    jdbc.update(
        "INSERT INTO agent_session(id,org_id,user_id,title) VALUES ('s1','org-1','u1','Synthetic"
            + " settlement')");
    jdbc.update(
        "INSERT INTO agent_turn(id,session_id,org_id,user_id,sequence,intent_type,status) VALUES"
            + " ('t1','s1','org-1','u1',1,'ANSWER','STREAMING')");
  }

  @Test
  void implementerPreparedCheckpointHasADurableTurnAndFailureRollsBackTogether() {
    var service =
        context.getBean(
            com.navneet.executespec.agentsession.subagent.ImplementerTurnLifecycle.class);
    var sessions =
        context.getBean(
            com.navneet.executespec.agentsession.repository.AgentSessionRepository.class);
    var session = sessions.findById("s1").orElseThrow();
    service.begin(
        session,
        "implementer-1",
        "synthetic objective",
        checkpoint("prepared", "implementer-1", "IMPLEMENTER_CHECKPOINT"));
    assertThat(
            jdbc.queryForObject(
                "SELECT status FROM agent_turn WHERE id='implementer-1'", String.class))
        .isEqualTo("STREAMING");
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                service.finish(
                    "implementer-1",
                    "COMPLETED",
                    "summary",
                    COST,
                    checkpoint("failed-event", "implementer-1", "x".repeat(49))))
        .isInstanceOf(RuntimeException.class);
    assertThat(
            jdbc.queryForObject(
                "SELECT status FROM agent_turn WHERE id='implementer-1'", String.class))
        .isEqualTo("STREAMING");
    assertThat(
            service.finish(
                "implementer-1",
                "FAILED",
                "summary",
                COST,
                checkpoint("terminal", "implementer-1", "IMPLEMENTER_CHECKPOINT")))
        .isTrue();
    assertThat(
            service.finish(
                "implementer-1",
                "COMPLETED",
                "late",
                COST,
                checkpoint("late", "implementer-1", "IMPLEMENTER_CHECKPOINT")))
        .isFalse();
    assertThat(
            jdbc.queryForObject(
                "SELECT status FROM agent_turn WHERE id='implementer-1'", String.class))
        .isEqualTo("FAILED");
  }

  @Test
  void failedPreparedCheckpointLeavesNoOrphanTurn() {
    var service =
        context.getBean(
            com.navneet.executespec.agentsession.subagent.ImplementerTurnLifecycle.class);
    var session =
        context
            .getBean(com.navneet.executespec.agentsession.repository.AgentSessionRepository.class)
            .findById("s1")
            .orElseThrow();
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                service.begin(
                    session,
                    "implementer-1",
                    "synthetic",
                    checkpoint("bad", "implementer-1", "x".repeat(49))))
        .isInstanceOf(RuntimeException.class);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM agent_turn WHERE id='implementer-1'", Integer.class))
        .isZero();
  }

  @Test
  void historyResetRefusesStreamingTurnThenClearsIdleTranscript() {
    var history = context.getBean(AgentSessionHistoryService.class);
    var user =
        new com.navneet.executespec.auth.security.AppUserDetails(
            com.navneet.executespec.auth.entity.AppUser.builder().id("u1").orgId("org-1").build(),
            null);
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> history.clear("s1", user))
        .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
        .hasMessageContaining("streaming");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_turn", Integer.class)).isEqualTo(1);
    jdbc.update("UPDATE agent_turn SET status='OK' WHERE id='t1'");
    assertThat(history.clear("s1", user).turnsDeleted()).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_session", Integer.class))
        .isEqualTo(1);
  }

  private static AgentActionEvent checkpoint(String id, String turn, String type) {
    return AgentActionEvent.builder()
        .id(id)
        .sessionId("s1")
        .turnId(turn)
        .type(type)
        .payloadJson("{}")
        .build();
  }

  @Test
  void concurrentCompletionsWriteOneUsageAndOneTerminalEvent() throws Exception {
    race(List.of("OK", "OK"));
    assertTerminal("OK", "STREAM_COMPLETED");
  }

  @Test
  void completionFailureAndDisconnectHaveOneCommittedWinner() throws Exception {
    race(List.of("OK", "ERROR", "CANCELLED"));
    String status =
        jdbc.queryForObject("SELECT status FROM agent_turn WHERE id='t1'", String.class);
    assertThat(status).isIn("OK", "ERROR", "CANCELLED");
    assertTerminal(
        status,
        Map.of(
                "OK",
                "STREAM_COMPLETED",
                "ERROR",
                "STREAM_FAILED",
                "CANCELLED",
                "STREAM_DISCONNECTED")
            .get(status));
  }

  @Test
  void committedCancellationCannotBeOverwrittenByLateSuccessOrFailure() {
    settle("CANCELLED");
    settle("OK");
    settle("ERROR");
    settle("CANCELLED");
    assertTerminal("CANCELLED", "STREAM_DISCONNECTED");
    assertThat(
            jdbc.queryForObject(
                "SELECT assistant_summary FROM agent_turn WHERE id='t1'", String.class))
        .isEqualTo("partial");
  }

  @Test
  void eventWriteFailureRollsBackTurnAndUsageBeforeRetry() {
    jdbc.execute(
        "ALTER TABLE agent_action_event ADD CONSTRAINT synthetic_event_failure CHECK (type <>"
            + " 'STREAM_COMPLETED')");
    try {
      assertThatThrownBy(() -> settle("OK")).isInstanceOf(RuntimeException.class);
      assertThat(jdbc.queryForObject("SELECT status FROM agent_turn WHERE id='t1'", String.class))
          .isEqualTo("STREAMING");
      assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_usage_ledger", Long.class))
          .isZero();
      assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_action_event", Long.class))
          .isZero();
    } finally {
      jdbc.execute("ALTER TABLE agent_action_event DROP CONSTRAINT synthetic_event_failure");
    }
    settle("OK");
    assertTerminal("OK", "STREAM_COMPLETED");
  }

  @Test
  void settlementRequiresAnOwningTransaction() {
    assertThatThrownBy(() -> lifecycle.complete(ctx(), "answer", COST, "OK"))
        .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
  }

  private void race(List<String> outcomes) throws Exception {
    // Hold the real row while all independent transactions reach their contested DB operation.
    // Before the repair they read STREAMING and block on writes (including event foreign-key
    // checks); afterwards they block on SELECT FOR UPDATE.
    try (Connection blocker = dataSource.getConnection();
        var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      blocker.setAutoCommit(false);
      try (var statement = blocker.createStatement()) {
        statement.executeQuery("SELECT id FROM agent_turn WHERE id='t1' FOR UPDATE").close();
      }
      var futures = new ArrayList<java.util.concurrent.Future<?>>();
      for (String outcome : outcomes) futures.add(pool.submit(() -> settle(outcome)));
      try {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        int waiting;
        do {
          waiting =
              jdbc.queryForObject(
                  "SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND"
                      + " wait_event_type='Lock'",
                  Integer.class);
          if (waiting >= outcomes.size()) break;
          Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        assertThat(waiting)
            .as("all independent transactions reached PostgreSQL lock contention")
            .isGreaterThanOrEqualTo(outcomes.size());
      } finally {
        blocker.rollback();
      }
      for (var future : futures) future.get(20, TimeUnit.SECONDS);
    }
  }

  private static void settle(String outcome) {
    transactions.executeWithoutResult(
        ignored -> {
          switch (outcome) {
            case "OK" -> lifecycle.complete(ctx(), "answer", COST, "OK");
            case "ERROR" -> lifecycle.fail(ctx(), "failure", COST);
            case "CANCELLED" -> lifecycle.disconnect(ctx(), "partial", COST);
            default -> throw new IllegalArgumentException(outcome);
          }
        });
  }

  private void assertTerminal(String status, String event) {
    assertThat(jdbc.queryForObject("SELECT status FROM agent_turn WHERE id='t1'", String.class))
        .isEqualTo(status);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM agent_usage_ledger WHERE source_type='AGENT_TURN' AND"
                    + " source_id='t1'",
                Long.class))
        .isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM agent_action_event WHERE turn_id='t1'", Long.class))
        .isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT type FROM agent_action_event WHERE turn_id='t1'", String.class))
        .isEqualTo(event);
    assertThat(jdbc.queryForObject("SELECT sum(cost_usd) FROM agent_usage_ledger", Double.class))
        .isEqualTo(COST.costUsd());
  }

  private static AgentSessionService.StreamTurnContext ctx() {
    return new AgentSessionService.StreamTurnContext(
        "s1", "t1", 1, null, null, "org-1", "u1", "synthetic", "synthetic-model", null);
  }

  @TestConfiguration
  @EnableTransactionManagement
  static class Config {
    @Bean
    LocalContainerEntityManagerFactoryBean entityManagerFactory() {
      var factory = new LocalContainerEntityManagerFactoryBean();
      factory.setDataSource(dataSource);
      factory.setManagedTypes(
          PersistenceManagedTypes.of(
              com.navneet.executespec.agentsession.entity.AgentSession.class.getName(),
              AgentTurn.class.getName(),
              AgentActionEvent.class.getName(),
              AgentUsageLedger.class.getName()));
      factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
      factory.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "validate"));
      return factory;
    }

    @Bean
    JpaTransactionManager transactionManager(EntityManagerFactory factory) {
      return new JpaTransactionManager(factory);
    }

    @Bean
    EntityManager entityManager(EntityManagerFactory factory) {
      return SharedEntityManagerCreator.createSharedEntityManager(factory);
    }

    @Bean
    com.navneet.executespec.agentsession.repository.AgentSessionRepository sessions(
        EntityManager em) {
      return new JpaRepositoryFactory(em)
          .getRepository(
              com.navneet.executespec.agentsession.repository.AgentSessionRepository.class);
    }

    @Bean
    com.navneet.executespec.agentsession.subagent.ImplementerTurnLifecycle implementerLifecycle(
        com.navneet.executespec.agentsession.repository.AgentSessionRepository sessions,
        AgentTurnRepository turns,
        AgentActionEventRepository events) {
      return new com.navneet.executespec.agentsession.subagent.ImplementerTurnLifecycle(
          sessions, turns, events);
    }

    @Bean
    AgentSessionLifecycleService sessionLifecycle(
        com.navneet.executespec.agentsession.repository.AgentSessionRepository sessions,
        AgentTurnRepository turns,
        AgentActionEventRepository events,
        AgentEventRecorder recorder) {
      return new AgentSessionLifecycleService(
          sessions,
          turns,
          events,
          recorder,
          org.mockito.Mockito.mock(LocalHandsStateService.class),
          org.mockito.Mockito.mock(
              com.navneet.executespec.agentsession.subagent.SubagentProtocolService.class),
          org.mockito.Mockito.mock(
              com.navneet.executespec.state.repository.PipelineRunRepository.class));
    }

    @Bean
    AgentSessionHistoryService history(
        AgentSessionLifecycleService lifecycle,
        com.navneet.executespec.agentsession.repository.AgentSessionRepository sessions,
        AgentTurnRepository turns,
        AgentActionEventRepository events) {
      return new AgentSessionHistoryService(lifecycle, sessions, turns, events);
    }

    @Bean
    AgentTurnRepository turns(EntityManager em) {
      return new JpaRepositoryFactory(em).getRepository(AgentTurnRepository.class);
    }

    @Bean
    AgentActionEventRepository events(EntityManager em) {
      return new JpaRepositoryFactory(em).getRepository(AgentActionEventRepository.class);
    }

    @Bean
    AgentUsageLedgerRepository usage(EntityManager em) {
      return new JpaRepositoryFactory(em).getRepository(AgentUsageLedgerRepository.class);
    }

    @Bean
    AgentEventRecorder recorder(AgentActionEventRepository repo) {
      return new AgentEventRecorder(repo, new ObjectMapper());
    }

    @Bean
    AgentStreamTurnLifecycle lifecycle(
        AgentTurnRepository turns, AgentEventRecorder recorder, AgentUsageLedgerRepository usage) {
      return new AgentStreamTurnLifecycle(turns, recorder, usage);
    }
  }
}
