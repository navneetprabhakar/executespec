package com.navneet.executespec.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import javax.sql.DataSource;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;

import com.navneet.executespec.crypto.SimpleKeyEncryptionService;
import com.navneet.executespec.report.ValidationReportRepository;
import com.navneet.executespec.report.entity.ValidationReport;
import com.navneet.executespec.state.entity.AgentTask;
import com.navneet.executespec.state.entity.PipelineRun;
import com.navneet.executespec.state.repository.AgentTaskRepository;
import com.navneet.executespec.state.repository.PipelineRunRepository;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.annotation.*;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.hibernate5.SpringBeanContainer;
import org.springframework.orm.jpa.*;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Real PostgreSQL transactions and production repositories; entity-generated isolated schema. Does
 * not qualify the complete Flyway chain, RLS or unrelated lifecycle triggers.
 */
@Tag("integration")
class ContinuationRecoveryAtomicityPostgresIntegrationTest {
  static AnnotationConfigApplicationContext spring;
  static DriverManagerDataSource admin;
  static DataSource dataSource;
  static PostgreSQLContainer<?> container;
  static String schema;
  static JdbcTemplate jdbc;
  static PipelineRunRepository runs;
  static AgentTaskRepository tasks;
  static ValidationReportRepository reports;
  static JpaTransactionManager manager;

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
    schema = "recovery_" + UUID.randomUUID().toString().replace("-", "");
    new JdbcTemplate(admin).execute("CREATE SCHEMA " + schema);
    dataSource =
        new DriverManagerDataSource(
            url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema, user, password);
    jdbc = new JdbcTemplate(dataSource);
    spring = new AnnotationConfigApplicationContext(Config.class);
    manager = spring.getBean(JpaTransactionManager.class);
    EntityManager em =
        SharedEntityManagerCreator.createSharedEntityManager(
            spring.getBean(EntityManagerFactory.class));
    var factory = new JpaRepositoryFactory(em);
    runs = factory.getRepository(PipelineRunRepository.class);
    tasks = factory.getRepository(AgentTaskRepository.class);
    reports = factory.getRepository(ValidationReportRepository.class);
  }

  @AfterAll
  static void stop() {
    if (spring != null) spring.close();
    if (admin != null && schema != null)
      new JdbcTemplate(admin).execute("DROP SCHEMA " + schema + " CASCADE");
    if (container != null) container.stop();
  }

  @BeforeEach
  void seed() {
    jdbc.execute("TRUNCATE pipeline_run, agent_task, validation_report CASCADE");
    new TransactionTemplate(manager)
        .executeWithoutResult(
            ignored -> {
              runs.saveAndFlush(
                  PipelineRun.builder()
                      .runId("recovery-run")
                      .status("WORKING")
                      .executionHeartbeat(Instant.now().minus(Duration.ofHours(5)))
                      .build());
              tasks.saveAndFlush(
                  AgentTask.builder()
                      .taskId("recovery-task")
                      .runId("recovery-run")
                      .status("WORKING")
                      .continuationApprovalId("approval")
                      .continuationApprovalProposalDigest("a".repeat(64))
                      .continuationApprovalStatus("QUEUED")
                      .continuationApprovalUpdatedAt(Instant.now().minus(Duration.ofHours(5)))
                      .build());
              reports.saveAndFlush(
                  ValidationReport.builder()
                      .id("recovery-report")
                      .runId("recovery-run")
                      .status("COMPLETE")
                      .build());
            });
  }

  private ContinuationApprovalRecoveryService recovery(
      ValidationReportRepository reportRepository) {
    var service = new ContinuationApprovalRecoveryService(tasks, runs, reportRepository, manager);
    ReflectionTestUtils.setField(service, "approvalStaleAfter", Duration.ofHours(4));
    return service;
  }

  @Test
  void failedEvidenceWriteRollsBackReceiptAndRunThenRetrySettlesEverything() {
    var failing = mock(ValidationReportRepository.class);
    when(failing.findByRunId("recovery-run"))
        .thenThrow(new IllegalStateException("synthetic unavailable evidence store"));
    recovery(failing).recoverStaleApprovals();
    assertState("QUEUED", "WORKING", "COMPLETE");
    recovery(reports).recoverStaleApprovals();
    assertState("FAILED", "FAILED", "STALE");
  }

  @Test
  void concurrentSweepsSettleOneReceiptWithoutLostWrites() throws Exception {
    try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
      var first = pool.submit(() -> recovery(reports).recoverStaleApprovals());
      var second = pool.submit(() -> recovery(reports).recoverStaleApprovals());
      first.get(15, java.util.concurrent.TimeUnit.SECONDS);
      second.get(15, java.util.concurrent.TimeUnit.SECONDS);
    }
    assertState("FAILED", "FAILED", "STALE");
  }

  @Test
  void cancellationRemainsTerminalWhileUncertainApprovalIsInvalidated() {
    jdbc.update("UPDATE pipeline_run SET status='CANCELLED' WHERE run_id='recovery-run'");
    recovery(reports).recoverStaleApprovals();
    assertState("FAILED", "CANCELLED", "STALE");
  }

  @Test
  void freshHeartbeatKeepsReceiptAndEvidenceIntact() {
    jdbc.update("UPDATE pipeline_run SET execution_heartbeat=now() WHERE run_id='recovery-run'");
    recovery(reports).recoverStaleApprovals();
    assertState("QUEUED", "WORKING", "COMPLETE");
  }

  @Test
  void scannerFailureCannotOverwriteCancellationOrNewHeartbeat() {
    var snapshot = runs.findById("recovery-run").orElseThrow();
    jdbc.update("UPDATE pipeline_run SET status='CANCELLED' WHERE run_id='recovery-run'");
    assertThat(failSnapshot(snapshot)).isZero();
    jdbc.update(
        "UPDATE pipeline_run SET status='WORKING', execution_heartbeat=now() WHERE"
            + " run_id='recovery-run'");
    assertThat(failSnapshot(snapshot)).isZero();
    var current = runs.findById("recovery-run").orElseThrow();
    assertThat(failSnapshot(current)).isEqualTo(1);
    assertThat(runs.findById("recovery-run").orElseThrow().getStatusReason())
        .isEqualTo("STARTUP_RECOVERY_FAILED");
  }

  @Test
  void cancellationFencesStatusPauseResumeAndReviewSettlement() {
    UUID review = UUID.randomUUID();
    jdbc.update(
        "UPDATE pipeline_run SET status='CANCELLED',review_attempt_id=? WHERE"
            + " run_id='recovery-run'",
        review);
    new TransactionTemplate(manager)
        .executeWithoutResult(
            ignored -> {
              assertThat(runs.transitionActiveStatus("recovery-run", "WORKING", "REVIEWING"))
                  .isZero();
              assertThat(runs.claimPause("recovery-run", Instant.now())).isZero();
              assertThat(runs.updatePlanMetadata("recovery-run", 1, "WORKING", "{}", null))
                  .isZero();
              assertThat(runs.updateReviewMetadata("recovery-run", review, "{}")).isZero();
              assertThat(runs.updateWorkspaceMetadata("recovery-run", "/synthetic/workspace"))
                  .isZero();
              assertThat(runs.updateTitleMetadata("recovery-run", "synthetic title")).isZero();
              assertThat(runs.claimPausedResume("recovery-run", Instant.now())).isZero();
              assertThat(
                      runs.claimReviewAttempt("recovery-run", "COMPLETE", null, UUID.randomUUID()))
                  .isZero();
              assertThat(
                      runs.settleReviewStatus(
                          "recovery-run", "COMPLETE", null, Instant.now(), review))
                  .isZero();
            });
    assertThat(runs.findById("recovery-run").orElseThrow().getStatus()).isEqualTo("CANCELLED");
  }

  @Test
  void pauseAndResumeAreSingleClaimsAndPreserveIndependentUsage() {
    jdbc.update("UPDATE pipeline_run SET total_input_tokens=42 WHERE run_id='recovery-run'");
    new TransactionTemplate(manager)
        .executeWithoutResult(
            ignored -> {
              assertThat(runs.claimPause("recovery-run", Instant.now())).isEqualTo(1);
              assertThat(runs.claimPause("recovery-run", Instant.now())).isZero();
              assertThat(runs.claimPausedResume("recovery-run", Instant.now())).isEqualTo(1);
              assertThat(runs.claimPausedResume("recovery-run", Instant.now())).isZero();
            });
    var run = runs.findById("recovery-run").orElseThrow();
    assertThat(run.getPauseCount()).isEqualTo(1);
    assertThat(run.getTotalInputTokens()).isEqualTo(42);
    assertThat(run.getStatus()).isEqualTo("WORKING");
  }

  @Test
  void onlyTheCurrentReviewInvocationCanSettle() {
    jdbc.update(
        "UPDATE pipeline_run SET status='COMPLETE',completed_at=NULL WHERE run_id='recovery-run'");
    UUID oldAttempt = UUID.randomUUID(), currentAttempt = UUID.randomUUID();
    new TransactionTemplate(manager)
        .executeWithoutResult(
            ignored -> {
              assertThat(runs.claimReviewAttempt("recovery-run", "COMPLETE", null, currentAttempt))
                  .isEqualTo(1);
              assertThat(runs.claimReviewAttempt("recovery-run", "COMPLETE", null, oldAttempt))
                  .isZero();
              assertThat(
                      runs.settleReviewStatus(
                          "recovery-run", "FAILED", "old", Instant.now(), oldAttempt))
                  .isZero();
              assertThat(
                      runs.settleReviewStatus(
                          "recovery-run", "COMPLETE", null, Instant.now(), currentAttempt))
                  .isEqualTo(1);
            });
    assertThat(runs.findById("recovery-run").orElseThrow().getStatus()).isEqualTo("COMPLETE");
  }

  @Test
  void historyRollbackRequiresExactApprovalAndExactPriorDocument() {
    var task = tasks.findById("recovery-task").orElseThrow();
    new TransactionTemplate(manager)
        .executeWithoutResult(
            ignored -> {
              assertThat(
                      tasks.replaceClaimedContinuationHistory(
                          task.getTaskId(),
                          task.getContinuationApprovalId(),
                          task.getContinuationApprovalProposalDigest(),
                          null,
                          "[{\"status\":\"APPROVED\"}]"))
                  .isEqualTo(1);
              assertThat(
                      tasks.replaceClaimedContinuationHistory(
                          task.getTaskId(),
                          task.getContinuationApprovalId(),
                          task.getContinuationApprovalProposalDigest(),
                          null,
                          "[]"))
                  .isZero();
              assertThat(
                      tasks.replaceClaimedContinuationHistory(
                          task.getTaskId(),
                          "different-approval",
                          task.getContinuationApprovalProposalDigest(),
                          "[{\"status\":\"APPROVED\"}]",
                          null))
                  .isZero();
            });
    assertThat(tasks.findById("recovery-task").orElseThrow().getStatus()).isEqualTo("WORKING");
  }

  @Test
  void routeWriteRequiresCapturedRecoveryGenerationAndPreservesTaskState() {
    jdbc.update(
        "UPDATE agent_task SET recovery_attempt=2,goal_doneness_json='current evidence' WHERE"
            + " task_id='recovery-task'");
    new TransactionTemplate(manager)
        .executeWithoutResult(
            ignored -> {
              assertThat(
                      tasks.updateInitialRoute(
                          "recovery-task",
                          "recovery-run",
                          1,
                          "OPENAI",
                          "old-model",
                          "WORKHORSE",
                          "CODE",
                          "DEFAULT_MATRIX"))
                  .isZero();
              assertThat(
                      tasks.updateInitialRoute(
                          "recovery-task",
                          "recovery-run",
                          2,
                          "OPENAI",
                          "current-model",
                          "WORKHORSE",
                          "CODE",
                          "DEFAULT_MATRIX"))
                  .isEqualTo(1);
            });
    var task = tasks.findById("recovery-task").orElseThrow();
    assertThat(task.getModel()).isEqualTo("current-model");
    assertThat(task.getGoalDonenessJson()).isEqualTo("current evidence");
    assertThat(task.getStatus()).isEqualTo("WORKING");
  }

  @Test
  void delayedGoalDecisionCannotOverwriteNewRecoveryOrCancellation() {
    jdbc.update(
        "UPDATE agent_task SET task_id='recovery_T1',recovery_attempt=2,goal_doneness_json='current"
            + " evidence' WHERE task_id='recovery-task'");
    var persistence =
        new com.navneet.executespec.harness.TaskStatusPersistenceService(
            tasks, mock(com.navneet.executespec.cost.RunCostTracker.class), runs);
    new TransactionTemplate(manager)
        .executeWithoutResult(
            ignored -> {
              assertThat(persistence.persistGoalDecisionJson("recovery-run", "T1", "old", "old", 1))
                  .isEqualTo(
                      com.navneet.executespec.harness.TaskStatusPersistenceService.Result
                          .STALE_RECOVERY_ATTEMPT);
            });
    new TransactionTemplate(manager)
        .executeWithoutResult(
            ignored -> {
              assertThat(
                      persistence.persistContinuationDecisionJson(
                          "recovery-run", "T1", "old advice", 1))
                  .isEqualTo(
                      com.navneet.executespec.harness.TaskStatusPersistenceService.Result
                          .STALE_RECOVERY_ATTEMPT);
              assertThat(
                      persistence.persistContinuationDecisionJson(
                          "recovery-run", "T1", "current advice", 2))
                  .isEqualTo(
                      com.navneet.executespec.harness.TaskStatusPersistenceService.Result.UPDATED);
            });
    assertThat(tasks.findById("recovery_T1").orElseThrow().getGoalDonenessJson())
        .isEqualTo("current evidence");
    assertThat(tasks.findById("recovery_T1").orElseThrow().getContinuationDecisionJson())
        .isEqualTo("current advice");
    jdbc.update("UPDATE agent_task SET status='CANCELLED' WHERE task_id='recovery_T1'");
    new TransactionTemplate(manager)
        .executeWithoutResult(
            ignored -> {
              assertThat(
                      persistence.persistGoalDecisionJson("recovery-run", "T1", "late", "late", 2))
                  .isEqualTo(
                      com.navneet.executespec.harness.TaskStatusPersistenceService.Result
                          .CANCELLED_WINS);
            });
    assertThat(tasks.findById("recovery_T1").orElseThrow().getGoalDonenessJson())
        .isEqualTo("current evidence");
  }

  private int failSnapshot(PipelineRun run) {
    return new TransactionTemplate(manager)
        .execute(
            ignored ->
                runs.failRecoveryCandidate(
                    run.getRunId(),
                    run.getStatus(),
                    run.getExecutingInstance(),
                    run.getExecutionHeartbeat(),
                    run.getResumeAttempts(),
                    "synthetic recovery refusal",
                    Instant.now()));
  }

  private void assertState(String receipt, String run, String report) {
    assertThat(tasks.findById("recovery-task").orElseThrow().getContinuationApprovalStatus())
        .isEqualTo(receipt);
    assertThat(runs.findById("recovery-run").orElseThrow().getStatus()).isEqualTo(run);
    assertThat(reports.findByRunId("recovery-run").orElseThrow().getStatus()).isEqualTo(report);
  }

  @Configuration
  @EnableTransactionManagement
  static class Config {
    @Bean
    SimpleKeyEncryptionService encryptionService() {
      return mock(SimpleKeyEncryptionService.class);
    }

    @Bean
    LocalContainerEntityManagerFactoryBean entityManagerFactory(
        ConfigurableListableBeanFactory beans) {
      var factory = new LocalContainerEntityManagerFactoryBean();
      factory.setDataSource(dataSource);
      factory.setManagedTypes(
          PersistenceManagedTypes.of(
              PipelineRun.class.getName(),
              AgentTask.class.getName(),
              ValidationReport.class.getName()));
      factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
      factory.setJpaPropertyMap(
          Map.of(
              "hibernate.hbm2ddl.auto",
              "create",
              "hibernate.physical_naming_strategy",
              "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy",
              "hibernate.resource.beans.container",
              new SpringBeanContainer(beans)));
      return factory;
    }

    @Bean
    JpaTransactionManager transactionManager(EntityManagerFactory factory) {
      return new JpaTransactionManager(factory);
    }
  }
}
