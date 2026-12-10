package com.navneet.executespec.executioncontext;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.sql.DataSource;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;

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
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Real Hibernate/Spring heartbeat transactions against the owning migration triggers. This fixture
 * isolates operation lifecycle; dependency-only tables are minimal and no provider/budget/intent
 * admission or whole migration-chain qualification is claimed. Set
 * repair.postgres.url/user/password for disposable local PostgreSQL, otherwise PostgreSQL 16
 * Testcontainers is used.
 */
@Tag("integration")
class LlmOperationHeartbeatPostgresIntegrationTest {
  static AnnotationConfigApplicationContext spring;
  static DataSource dataSource;
  static DriverManagerDataSource admin;
  static PostgreSQLContainer<?> container;
  static String schema;
  static JdbcTemplate jdbc;
  static TransactionTemplate transactions;
  static LlmExecutionOperationService service;
  static LlmExecutionOperationRepository operations;
  static LlmExecutionContextRepository contexts;
  static final LlmExecutionReference REFERENCE =
      new LlmExecutionReference("ctx-heartbeat", LlmExecutionScope.platformInternal());
  static final LlmExecutionOperationDescriptor DESCRIPTOR =
      LlmExecutionOperationDescriptor.of("review/heartbeat", "REVIEW", "synthetic-heartbeat", 3);
  LlmExecutionOperationClaim claim;
  Instant protectedUntil;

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
    schema = "heartbeat_" + UUID.randomUUID().toString().replace("-", "");
    new JdbcTemplate(admin).execute("CREATE SCHEMA " + schema);
    dataSource =
        new DriverManagerDataSource(
            url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema, user, password);
    jdbc = new JdbcTemplate(dataSource);
    // Dependency stubs are never mapped/used as product entities. All context/operation DDL and
    // lifecycle triggers below come verbatim from the owning migrations.
    jdbc.execute("CREATE TABLE run_step_usage (llm_execution_context_id varchar(64))");
    jdbc.execute("CREATE TABLE pipeline_run (org_id varchar(64))");
    jdbc.execute(
        "CREATE TABLE llm_usage_attempt_intent (llm_execution_context_id varchar(64), started_at"
            + " timestamptz)");
    for (String migration :
        List.of(
            "V282__durable_llm_execution_context.sql",
            "V316__llm_execution_context_provider_call_reservation.sql",
            "V350__separate_llm_credential_org_from_tenant.sql",
            "V351__llm_execution_operation_fencing_foundation.sql",
            "V354__atomic_llm_operation_admission.sql")) {
      jdbc.execute(
          new ClassPathResource("db/migration/" + migration)
              .getContentAsString(StandardCharsets.UTF_8));
    }
    spring = new AnnotationConfigApplicationContext(Config.class);
    transactions = new TransactionTemplate(spring.getBean(JpaTransactionManager.class));
    service = spring.getBean(LlmExecutionOperationService.class);
    operations = spring.getBean(LlmExecutionOperationRepository.class);
    contexts = spring.getBean(LlmExecutionContextRepository.class);
  }

  @AfterAll
  static void stop() {
    if (spring != null) spring.close();
    if (admin != null && schema != null)
      new JdbcTemplate(admin).execute("DROP SCHEMA " + schema + " CASCADE");
    if (container != null) container.stop();
  }

  @BeforeEach
  void seedAdmittedOperation() {
    jdbc.execute("TRUNCATE llm_execution_operation, llm_execution_context CASCADE");
    jdbc.update(
        "INSERT INTO"
            + " llm_execution_context(id,context_type,feature,source_type,source_id,correlation_id,scope_mode,isolation_key,key_source_mode,allowed_providers_json,allowed_provider_models_json,provider_key_sources_json,model_overrides_json,routing_mode,route_snapshot_version,status,max_attempts,idempotency_key,request_fingerprint)"
            + " VALUES"
            + " ('ctx-heartbeat','INTERNAL_TEST','test','INTERNAL','source','correlation','PLATFORM_INTERNAL','platform:internal','SYSTEM','[]'::jsonb,'{}'::jsonb,'{}'::jsonb,'{}'::jsonb,'PROVIDER_PREFERRED',1,'QUEUED',1,'heartbeat-idem',repeat('e',64))");
    claim =
        service
            .claimOrResume(REFERENCE, DESCRIPTOR, "owner-a", Duration.ofSeconds(30))
            .orElseThrow();
    transactions.executeWithoutResult(
        status -> {
          var operation =
              operations.findForUpdate(claim.operationId(), REFERENCE.contextId()).orElseThrow();
          Instant now = contexts.databaseNow();
          protectedUntil = now.plusSeconds(675);
          assertThat(
                  operation.admitTransport(
                      "owner-a", claim.leaseToken(), claim.attempt(), now, protectedUntil))
              .isTrue();
          operations.saveAndFlush(operation);
        });
  }

  @Test
  void shortHeartbeatAndResumePreserveTheAdmittedLeaseAndNoReclaimHorizon() {
    assertThat(service.heartbeat(claim, "owner-a", Duration.ofSeconds(30))).isTrue();
    assertThat(service.resumeOwned(claim, "owner-a", Duration.ofSeconds(30))).contains(claim);
    assertThat(timestamp("lease_expires_at")).isEqualTo(protectedUntil);
    assertThat(timestamp("not_reclaim_before")).isEqualTo(protectedUntil);
    assertThat(service.claimOrResume(REFERENCE, DESCRIPTOR, "owner-b", Duration.ofSeconds(30)))
        .isEmpty();
  }

  @Test
  void longerHeartbeatExtendsOwnershipWithoutRewritingTransportHorizon() {
    Instant before = contexts.databaseNow();
    assertThat(service.heartbeat(claim, "owner-a", Duration.ofSeconds(900))).isTrue();
    assertThat(timestamp("lease_expires_at")).isAfterOrEqualTo(before.plusSeconds(900));
    assertThat(timestamp("not_reclaim_before")).isEqualTo(protectedUntil);
  }

  @Test
  void staleTokenAndCancellationCannotExtendOrResurrectAuthority() {
    var stale =
        new LlmExecutionOperationClaim(
            REFERENCE, claim.operationId(), claim.invocation(), claim.attempt(), UUID.randomUUID());
    assertThat(service.heartbeat(stale, "owner-a", Duration.ofSeconds(900))).isFalse();
    assertThat(service.requestCancellation(REFERENCE, DESCRIPTOR.operationKey()))
        .contains(LlmExecutionOperation.Status.CANCEL_REQUESTED);
    assertThat(service.heartbeat(claim, "owner-a", Duration.ofSeconds(900))).isFalse();
    assertThat(service.resumeOwned(claim, "owner-a", Duration.ofSeconds(900))).isEmpty();
    assertThat(timestamp("lease_expires_at")).isEqualTo(protectedUntil);
    assertThat(timestamp("not_reclaim_before")).isEqualTo(protectedUntil);
  }

  private Instant timestamp(String column) {
    return jdbc.queryForObject(
        "SELECT " + column + " FROM llm_execution_operation WHERE id=?",
        Instant.class,
        claim.operationId());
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
              LlmExecutionContext.class.getName(), LlmExecutionOperation.class.getName()));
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
    LlmExecutionContextRepository contexts(EntityManager em) {
      return new JpaRepositoryFactory(em).getRepository(LlmExecutionContextRepository.class);
    }

    @Bean
    LlmExecutionOperationRepository operations(EntityManager em) {
      return new JpaRepositoryFactory(em).getRepository(LlmExecutionOperationRepository.class);
    }

    @Bean
    LlmExecutionOperationService operationsService(
        LlmExecutionContextRepository contexts, LlmExecutionOperationRepository operations) {
      return new LlmExecutionOperationService(contexts, operations);
    }
  }
}
