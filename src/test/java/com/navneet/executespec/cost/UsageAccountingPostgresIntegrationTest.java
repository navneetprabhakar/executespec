package com.navneet.executespec.cost;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.navneet.executespec.observability.Metrics;

import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Owning usage migrations and real Spring transactions; other module tables are dependency stubs.
 */
@Tag("integration")
class UsageAccountingPostgresIntegrationTest {
  static DataSource dataSource;
  static DriverManagerDataSource admin;
  static PostgreSQLContainer<?> container;
  static AnnotationConfigApplicationContext spring;
  static JdbcTemplate jdbc;
  static String schema;
  static LlmUsageTerminalOutboxStore store;
  RunTokenAttributor attributor;
  LlmUsageTerminalOutbox outbox;

  @BeforeAll
  static void start() throws Exception {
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
    schema = "accounting_" + UUID.randomUUID().toString().replace("-", "");
    new JdbcTemplate(admin).execute("CREATE SCHEMA " + schema);
    dataSource =
        new DriverManagerDataSource(
            url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema, user, password);
    jdbc = new JdbcTemplate(dataSource);
    jdbc.execute("CREATE TABLE llm_execution_context (id varchar(64) PRIMARY KEY)");
    jdbc.execute(
        "CREATE TABLE pipeline_run (run_id varchar(96) PRIMARY KEY, org_id varchar(64),"
            + " created_by_user_id varchar(64), project_id varchar(64), actual_cost_usd double"
            + " precision)");
    jdbc.execute(
        "CREATE TABLE managed_ai_usage_event (id varchar(160) PRIMARY KEY, org_id varchar(64),"
            + " source_type varchar(32), created_at timestamptz, input_tokens bigint, output_tokens"
            + " bigint, reasoning_tokens bigint, cache_read_tokens bigint, cache_write_tokens"
            + " bigint, raw_cost_usd double precision, ai_credits_charged bigint)");
    for (String migration :
        List.of(
            "V243__run_step_usage.sql",
            "V283__canonical_llm_attempt_usage.sql",
            "V293__immutable_llm_usage_causality.sql",
            "V298__durable_llm_usage_terminal_outbox.sql")) {
      jdbc.execute(
          new ClassPathResource("db/migration/" + migration)
              .getContentAsString(StandardCharsets.UTF_8));
    }
    // Audit joins into other modules; not a full migration-chain or ORM boot fixture.
    jdbc.execute(
        "ALTER TABLE llm_usage_attempt_intent ADD human_role_snapshot varchar(64), ADD"
            + " role_provenance varchar(64)");
    jdbc.execute("CREATE TABLE app_user (id varchar(64), org_id varchar(64), email text)");
    jdbc.execute("CREATE TABLE project (id varchar(64), org_id varchar(64), name text)");
    jdbc.execute(
        "CREATE TABLE agent_turn (id varchar(96), org_id varchar(64), linked_run_id varchar(96),"
            + " session_id varchar(96))");
    jdbc.execute(
        "CREATE TABLE agent_session (id varchar(96), org_id varchar(64), run_id varchar(96))");
    spring = new AnnotationConfigApplicationContext(Config.class);
    store = spring.getBean(LlmUsageTerminalOutboxStore.class);
  }

  @AfterAll
  static void stop() {
    if (spring != null) spring.close();
    if (admin != null && schema != null)
      new JdbcTemplate(admin).execute("DROP SCHEMA " + schema + " CASCADE");
    if (container != null) container.stop();
  }

  @BeforeEach
  void reset() {
    jdbc.execute(
        "TRUNCATE llm_usage_terminal_outbox, run_step_usage, llm_usage_attempt_intent,"
            + " managed_ai_usage_event, pipeline_run CASCADE");
    jdbc.update(
        "INSERT INTO llm_execution_context(id) VALUES ('accounting-context') ON CONFLICT DO"
            + " NOTHING");
    attributor = mock(RunTokenAttributor.class);
    outbox = new LlmUsageTerminalOutbox(store, mock(Metrics.class), attributor, 20, 120);
    jdbc.update(
        "INSERT INTO pipeline_run(run_id,org_id,actual_cost_usd) VALUES ('run-1','org-1',0)");
  }

  private RunStepUsage seed(String id, double cost, long tokens) {
    return seed(id, cost, tokens, "run-1", java.time.Instant.parse("2026-07-18T12:00:00Z"));
  }

  private RunStepUsage seed(
      String id, double cost, long tokens, String runId, java.time.Instant at) {
    return seed(id, cost, tokens, runId, at, "ORG");
  }

  private RunStepUsage seedPlatform(String id, double cost, long tokens) {
    return seed(
        id, cost, tokens, "run-1", java.time.Instant.parse("2026-07-18T12:00:00Z"), "PLATFORM");
  }

  private RunStepUsage seed(
      String id, double cost, long tokens, String runId, java.time.Instant at, String keySource) {
    var row = LlmUsageTerminalOutboxTest.usage(id);
    row.setLlmExecutionContextId("accounting-context");
    row.setKeySource(keySource);
    row.setRunId(runId);
    row.setSourceId(runId);
    row.setCreatedAt(at);
    row.setCostUsd(cost);
    row.setInputTokens(tokens);
    jdbc.update(
        "INSERT INTO"
            + " llm_usage_attempt_intent(physical_attempt_id,logical_call_id,attempt_kind,attempt_ordinal,correlation_id,org_id,feature,source_type,source_id,run_id,agent_role,provider,model,model_tier,key_source,started_at,llm_execution_context_id,project_id)"
            + " VALUES"
            + " (?,'logical','PRIMARY',1,'corr','org-1','WORKER','PIPELINE_RUN',?,?,'WorkerAgent','synthetic','synthetic','CAPABLE',?,?,'accounting-context','project-1')",
        id,
        runId,
        runId,
        keySource,
        java.sql.Timestamp.from(row.getCreatedAt()));
    return row;
  }

  @Test
  void projectionFailureAfterCanonicalCommitRemainsRecoverableAndReplaysOnce() {
    var row = seed("attempt-projection", .01, 10);
    doThrow(new IllegalStateException("synthetic projection failure"))
        .when(attributor)
        .reconcileRunTotalsIfTerminal("run-1");
    assertThat(outbox.persist(row)).isEqualTo(LlmUsageTerminalOutbox.PersistResult.DURABLY_QUEUED);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM run_step_usage", Long.class)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT status FROM llm_usage_terminal_outbox", String.class))
        .isEqualTo("PENDING");
    jdbc.update("UPDATE llm_usage_terminal_outbox SET next_retry_at=NOW()");
    var nextProjection = mock(RunTokenAttributor.class);
    doAnswer(
            invocation -> {
              jdbc.update(
                  "UPDATE pipeline_run SET actual_cost_usd=GREATEST(actual_cost_usd,(SELECT"
                      + " sum(cost_usd) FROM run_step_usage WHERE run_id='run-1')) WHERE"
                      + " run_id='run-1'");
              return null;
            })
        .when(nextProjection)
        .reconcileRunTotalsIfTerminal("run-1");
    var restarted = new LlmUsageTerminalOutbox(store, mock(Metrics.class), nextProjection, 20, 120);
    restarted.replayPending();
    restarted.replayPending();
    assertThat(jdbc.queryForObject("SELECT status FROM llm_usage_terminal_outbox", String.class))
        .isEqualTo("COMPLETED");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM run_step_usage", Long.class)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT actual_cost_usd FROM pipeline_run", Double.class))
        .isEqualTo(.01);
    verify(nextProjection, times(1)).reconcileRunTotalsIfTerminal("run-1");
  }

  @Test
  void auditDoesNotPromotePositiveTokenZeroPriceToKnownCost() {
    var row = seed("attempt-unknown", 0, 10);
    outbox.persist(row);
    var report =
        new LlmUsageAuditService(jdbc)
            .report(
                LlmUsageAuditQuery.of(
                    "org-1", LocalDate.of(2026, 7, 18), LocalDate.of(2026, 7, 18), "UTC", 0, 100));
    assertThat(report.totals().unknownCostAttempts()).isEqualTo(1);
  }

  private LlmUsageAuditReport report() {
    return new LlmUsageAuditService(jdbc)
        .report(
            LlmUsageAuditQuery.of(
                "org-1", LocalDate.of(2026, 7, 18), LocalDate.of(2026, 7, 18), "UTC", 0, 100));
  }

  @Test
  void partialRunWindowIsIndeterminateRatherThanFalseMismatch() {
    outbox.persist(seed("inside", .01, 10));
    outbox.persist(
        seed("outside", .02, 20, "run-1", java.time.Instant.parse("2026-07-17T12:00:00Z")));
    jdbc.update("UPDATE pipeline_run SET actual_cost_usd=.03");
    assertThat(report().reconciliation().runTotals().status())
        .isEqualTo("INDETERMINATE_INCOMPLETE_OR_UNKNOWN_COST");
  }

  @Test
  void offsettingRunErrorsCannotBecomeAggregateMatch() {
    jdbc.update(
        "INSERT INTO pipeline_run(run_id,org_id,actual_cost_usd) VALUES ('run-2','org-1',.005)");
    outbox.persist(seed("first", .01, 10));
    outbox.persist(
        seed("second", .01, 10, "run-2", java.time.Instant.parse("2026-07-18T12:00:00Z")));
    jdbc.update("UPDATE pipeline_run SET actual_cost_usd=.015 WHERE run_id='run-1'");
    assertThat(report().reconciliation().runTotals().status()).isEqualTo("MISMATCH");
  }

  @Test
  void managedReconciliationCannotMatchUnknownCostEvenWhenProjectionCopiesZero() {
    var row = seedPlatform("unknown-managed", 0, 10);
    outbox.persist(row);
    jdbc.update(
        "INSERT INTO"
            + " managed_ai_usage_event(id,usage_event_id,org_id,source_type,created_at,input_tokens,output_tokens,reasoning_tokens,cache_read_tokens,cache_write_tokens,raw_cost_usd,ai_credits_charged)"
            + " VALUES ('managed','unknown-managed','org-1','PLATFORM',? ,10,5,3,2,1,0,0)",
        java.sql.Timestamp.from(row.getCreatedAt()));
    assertThat(report().reconciliation().managedAiEvents().unknownCostAttempts()).isEqualTo(1);
    assertThat(report().reconciliation().managedAiEvents().status())
        .isEqualTo("COVERAGE_INCOMPLETE_OR_NOT_MANAGED");
  }

  @Test
  void javaJpqlAndAuditSqlAgreeOnSuccessfulCostTruth() {
    var repository = spring.getBean(RunStepUsageRepository.class);
    long unknown = 0;
    double known = 0;
    double[][] cases = {{0, 0, 0}, {0, 10, 0}, {-1, 0, 0}, {.01, 10, 0}, {0, 0, 3}};
    for (int i = 0; i < cases.length; i++) {
      var row = seed("truth-" + i, cases[i][0], (long) cases[i][1]);
      row.setOutputTokens(0);
      row.setCacheWriteTokens(0);
      row.setReasoningTokens(0);
      row.setCacheReadTokens((long) cases[i][2]);
      outbox.persist(row);
      boolean expected = SuccessfulCostEvidence.known(row);
      if (expected) known += row.getCostUsd();
      else unknown++;
      assertThat(
              jdbc.queryForObject(
                  "SELECT "
                      + SuccessfulCostEvidence.SQL_KNOWN
                      + " FROM run_step_usage u WHERE physical_attempt_id=?",
                  Boolean.class,
                  row.getPhysicalAttemptId()))
          .isEqualTo(expected);
      assertThat(repository.countUnknownCostAttemptsByRunId("run-1")).isEqualTo(unknown);
      assertThat(repository.sumKnownCostByRunId("run-1")).isEqualTo(known);
      assertThat(report().totals().unknownCostAttempts()).isEqualTo(unknown);
      assertThat(report().totals().knownCostUsdLowerBound().doubleValue()).isEqualTo(known);
    }
  }

  @Test
  void workerLossAfterCanonicalCommitIsReclaimedAndStaleAckCannotComplete() {
    var row = seed("worker-loss", .01, 10);
    store.stage(row);
    var old =
        store
            .claimOne(row.getPhysicalAttemptId(), "old-worker", Duration.ofSeconds(30))
            .orElseThrow();
    assertThat(store.materializeForProjection(old, row)).isTrue();
    assertThat(store.claimOne(row.getPhysicalAttemptId(), "other-worker", Duration.ofSeconds(30)))
        .isEmpty();
    jdbc.update("UPDATE llm_usage_terminal_outbox SET lease_expires_at=NOW()-INTERVAL '1 second'");
    assertThat(store.acknowledge(old)).isFalse();
    outbox.replayPending();
    assertThat(store.acknowledge(old)).isFalse();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM run_step_usage", Long.class)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT status FROM llm_usage_terminal_outbox", String.class))
        .isEqualTo("COMPLETED");
    verify(attributor).reconcileRunTotalsIfTerminal("run-1");
  }

  @Test
  void acknowledgmentTransactionFailureRetainsCanonicalFactAndIdempotentProjection() {
    var row = seed("ack-failure", .01, 10);
    doAnswer(
            call -> {
              jdbc.update(
                  "UPDATE pipeline_run SET actual_cost_usd=GREATEST(actual_cost_usd,.01) WHERE"
                      + " run_id='run-1'");
              return null;
            })
        .when(attributor)
        .reconcileRunTotalsIfTerminal("run-1");
    jdbc.execute(
        "CREATE FUNCTION synthetic_ack_failure() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF"
            + " NEW.status='COMPLETED' THEN RAISE EXCEPTION 'synthetic ack failure'; END IF; RETURN"
            + " NEW; END $$");
    jdbc.execute(
        "CREATE TRIGGER synthetic_ack_failure BEFORE UPDATE ON llm_usage_terminal_outbox FOR EACH"
            + " ROW EXECUTE FUNCTION synthetic_ack_failure()");
    try {
      assertThat(outbox.persist(row))
          .isEqualTo(LlmUsageTerminalOutbox.PersistResult.DURABLY_QUEUED);
      assertThat(jdbc.queryForObject("SELECT status FROM llm_usage_terminal_outbox", String.class))
          .isEqualTo("PENDING");
      assertThat(jdbc.queryForObject("SELECT count(*) FROM run_step_usage", Long.class))
          .isEqualTo(1);
      assertThat(jdbc.queryForObject("SELECT actual_cost_usd FROM pipeline_run", Double.class))
          .isEqualTo(.01);
    } finally {
      jdbc.execute("DROP TRIGGER synthetic_ack_failure ON llm_usage_terminal_outbox");
      jdbc.execute("DROP FUNCTION synthetic_ack_failure()");
    }
    jdbc.update("UPDATE llm_usage_terminal_outbox SET next_retry_at=NOW()");
    outbox.replayPending();
    assertThat(jdbc.queryForObject("SELECT status FROM llm_usage_terminal_outbox", String.class))
        .isEqualTo("COMPLETED");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM run_step_usage", Long.class)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT actual_cost_usd FROM pipeline_run", Double.class))
        .isEqualTo(.01);
    verify(attributor, times(2)).reconcileRunTotalsIfTerminal("run-1");
  }

  @Test
  void explicitMissingUsageSurvivesOutboxAndReachesTokenBudgetQuery() {
    var unknown = seed("missing-usage", -1, 0);
    unknown.setProviderUsageRawJson(
        java.util.Map.of("usage_reported", 0, "accounted_cost_usd", -1));
    outbox.persist(unknown);
    var known = seed("measured", .01, 10);
    known.setProviderUsageRawJson(java.util.Map.of("usage_reported", 1));
    outbox.persist(known);
    var repository = spring.getBean(RunStepUsageRepository.class);
    assertThat(repository.countUnknownSuccessfulUsageAttemptsByContextId("accounting-context"))
        .isEqualTo(1);
    assertThat(repository.countUnknownSuccessfulCostAttemptsByContextId("accounting-context"))
        .isEqualTo(1);
    assertThat(repository.sumSuccessfulCostByContextId("accounting-context")).isEqualTo(.01);
  }

  private void managed(RunStepUsage row, double cost) {
    jdbc.update(
        "INSERT INTO"
            + " managed_ai_usage_event(id,usage_event_id,org_id,source_type,created_at,input_tokens,output_tokens,reasoning_tokens,cache_read_tokens,cache_write_tokens,raw_cost_usd,ai_credits_charged)"
            + " VALUES (?,?,'org-1','PLATFORM',?,10,5,3,2,1,?,0)",
        "event-" + row.getId(),
        row.getId(),
        java.sql.Timestamp.from(row.getCreatedAt()),
        cost);
  }

  @Test
  void knownCompleteMatchingCohortsStillMatchWithUnchangedReportVersion() {
    var row = seedPlatform("matching", .01, 10);
    outbox.persist(row);
    managed(row, .01);
    jdbc.update("UPDATE pipeline_run SET actual_cost_usd=.01");
    var report = report();
    assertThat(report.schemaVersion()).isEqualTo(4);
    assertThat(report.reconciliation().runTotals().status()).isEqualTo("MATCH");
    assertThat(report.reconciliation().managedAiEvents().status()).isEqualTo("MATCH");
  }

  @Test
  void offsettingManagedProjectionErrorsCannotBecomeMatch() {
    var first = seedPlatform("managed-first", .01, 10);
    outbox.persist(first);
    var second = seedPlatform("managed-second", .01, 10);
    outbox.persist(second);
    managed(first, .005);
    managed(second, .015);
    assertThat(report().reconciliation().managedAiEvents().status()).isEqualTo("MISMATCH");
  }

  @Test
  void reviewPublicationRecoversCanonicalTotalsOnAnotherWorkerAndKeepsMissingEvidenceUnknown() {
    var subject = UUID.randomUUID();
    var job =
        com.navneet.executespec.reviewjob.ReviewJobFixtures.job(
            com.navneet.executespec.reviewjob.ReviewBackgroundJobStore.Type.CODE_REVIEW,
            subject,
            "project-1",
            "org-1",
            "accounting-context");
    var projection = new ReviewUsageProjection(jdbc);
    assertThat(projection.forJob(job)).isEqualTo(ReviewUsageProjection.Totals.unknown());
    var row =
        seed(
            "review-canonical",
            .02,
            25,
            "code-review-" + subject,
            java.time.Instant.parse("2026-07-18T12:00:00Z"));
    row.setProviderUsageRawJson(java.util.Map.of("usage_reported", 1));
    outbox.persist(row);
    assertThat(projection.forJob(job)).isEqualTo(new ReviewUsageProjection.Totals(25L, 5L, .02));
    job =
        com.navneet.executespec.reviewjob.ReviewJobFixtures.job(
            job.type(), subject, "project-1", "other-org", "accounting-context");
    assertThat(projection.forJob(job)).isEqualTo(ReviewUsageProjection.Totals.unknown());
    job =
        com.navneet.executespec.reviewjob.ReviewJobFixtures.job(
            job.type(), subject, "project-1", "org-1", "other-context");
    assertThat(projection.forJob(job)).isEqualTo(ReviewUsageProjection.Totals.unknown());
    job =
        com.navneet.executespec.reviewjob.ReviewJobFixtures.job(
            job.type(), subject, "project-1", "org-1", "accounting-context");
    seed(
        "review-missing-terminal",
        .03,
        30,
        "code-review-" + subject,
        java.time.Instant.parse("2026-07-18T12:00:00Z"));
    assertThat(projection.forJob(job)).isEqualTo(ReviewUsageProjection.Totals.unknown());
  }

  @Test
  void reviewProjectionSeparatesMeasuredZeroFromLegacyZeroPlaceholders() {
    var subject = UUID.randomUUID();
    var job =
        com.navneet.executespec.reviewjob.ReviewJobFixtures.job(
            com.navneet.executespec.reviewjob.ReviewBackgroundJobStore.Type.PR_REVIEW,
            subject,
            "project-1",
            "org-1",
            "accounting-context");
    var zero =
        seed(
            "review-zero",
            0,
            0,
            "pr-review-" + subject,
            java.time.Instant.parse("2026-07-18T12:00:00Z"));
    zero.setOutputTokens(0);
    zero.setCacheReadTokens(0);
    zero.setCacheWriteTokens(0);
    zero.setReasoningTokens(0);
    zero.setProviderUsageRawJson(java.util.Map.of("usage_reported", 1));
    outbox.persist(zero);
    var projection = new ReviewUsageProjection(jdbc);
    assertThat(projection.forJob(job)).isEqualTo(new ReviewUsageProjection.Totals(0L, 0L, 0d));
    var legacy = seed("review-legacy-zero", 0, 0, "pr-review-" + subject, zero.getCreatedAt());
    legacy.setOutputTokens(0);
    legacy.setCacheReadTokens(0);
    legacy.setCacheWriteTokens(0);
    legacy.setReasoningTokens(0);
    outbox.persist(legacy);
    assertThat(projection.forJob(job)).isEqualTo(ReviewUsageProjection.Totals.unknown());
  }

  @TestConfiguration
  @EnableTransactionManagement
  static class Config {
    @Bean
    DataSource dataSource() {
      return dataSource;
    }

    @Bean
    org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean entityManagerFactory() {
      var factory = new org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean();
      factory.setDataSource(dataSource);
      factory.setManagedTypes(
          org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes.of(
              RunStepUsage.class.getName()));
      factory.setJpaVendorAdapter(
          new org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter());
      factory.setJpaPropertyMap(java.util.Map.of("hibernate.hbm2ddl.auto", "validate"));
      return factory;
    }

    @Bean
    org.springframework.orm.jpa.JpaTransactionManager transactionManager(
        jakarta.persistence.EntityManagerFactory factory) {
      return new org.springframework.orm.jpa.JpaTransactionManager(factory);
    }

    @Bean
    RunStepUsageRepository usageRepository(jakarta.persistence.EntityManagerFactory factory) {
      var em =
          org.springframework.orm.jpa.SharedEntityManagerCreator.createSharedEntityManager(factory);
      return new org.springframework.data.jpa.repository.support.JpaRepositoryFactory(em)
          .getRepository(RunStepUsageRepository.class);
    }

    @Bean
    LlmUsageTerminalOutboxStore store() {
      return new LlmUsageTerminalOutboxStore(jdbc, new ObjectMapper().findAndRegisterModules());
    }
  }
}
