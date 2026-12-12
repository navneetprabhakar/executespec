package com.navneet.executespec.workspacegeneration;

import static org.assertj.core.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Owning publication/environment migrations plus V404 on PostgreSQL. Dependency tables are minimal;
 * complete schema/RLS and independent historical retention holds are not qualified.
 */
@Tag("integration")
class PublicationRetentionRepairPostgresIntegrationTest {
  static DriverManagerDataSource admin;
  static PostgreSQLContainer<?> container;
  static String schema;
  static JdbcTemplate jdbc;
  static final UUID PREPARATION = UUID.fromString("00000000-0000-0000-0000-000000000001");
  static final UUID RECEIPT = UUID.fromString("00000000-0000-0000-0000-000000000002");
  static final UUID PROVISION = UUID.fromString("00000000-0000-0000-0000-000000000003");
  static final UUID ATTEMPT = UUID.fromString("00000000-0000-0000-0000-000000000004");

  @BeforeAll
  static void start() throws Exception {
    String url = System.getProperty("repair.postgres.url"),
        user = System.getProperty("repair.postgres.user", "test"),
        password = System.getProperty("repair.postgres.password", "test");
    if (url == null) {
      container = new PostgreSQLContainer<>("postgres:16-alpine");
      container.start();
      url = container.getJdbcUrl();
      user = container.getUsername();
      password = container.getPassword();
    }
    admin = new DriverManagerDataSource(url, user, password);
    schema = "publication_repair_" + UUID.randomUUID().toString().replace("-", "");
    new JdbcTemplate(admin).execute("CREATE SCHEMA " + schema);
    jdbc =
        new JdbcTemplate(
            new DriverManagerDataSource(
                url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema, user, password));
    jdbc.execute("CREATE TABLE project(id varchar PRIMARY KEY)");
    jdbc.execute(
        "CREATE TABLE pipeline_run(run_id varchar PRIMARY KEY,project_id varchar REFERENCES"
            + " project(id) ON DELETE CASCADE,run_mode varchar,build_protocol_version"
            + " varchar,accepted_workspace_generation varchar,accepted_generation_attempt_id"
            + " uuid,accepted_checkpoint_kind varchar,accepted_checkpoint_key"
            + " text,accepted_checkpoint_digest varchar,accepted_checkpoint_completed_at"
            + " timestamptz)");
    jdbc.execute(
        "CREATE TABLE validation_report(id varchar PRIMARY KEY,run_id varchar REFERENCES"
            + " pipeline_run(run_id) ON DELETE CASCADE,status varchar,workspace_generation"
            + " varchar,updated_at timestamptz)");
    jdbc.execute(
        "CREATE TABLE workspace_generation_attempt(id uuid PRIMARY KEY,run_id varchar REFERENCES"
            + " pipeline_run(run_id) ON DELETE CASCADE,build_protocol_version varchar,state"
            + " varchar)");
    for (String file :
        List.of(
            "V390__durable_publication_preparation.sql",
            "V392__fence_publication_attempt_recovery.sql",
            "V396__persist_build_environment_receipts.sql",
            "V404__restore_publication_identity_and_receipt_retention.sql")) {
      jdbc.execute(
          new ClassPathResource("db/migration/" + file).getContentAsString(StandardCharsets.UTF_8));
    }
  }

  @AfterAll
  static void stop() {
    if (admin != null && schema != null)
      new JdbcTemplate(admin).execute("DROP SCHEMA " + schema + " CASCADE");
    if (container != null) container.stop();
  }

  @BeforeEach
  void seed() {
    jdbc.execute(
        "TRUNCATE project, pipeline_run, validation_report, workspace_generation_attempt,"
            + " workspace_publication_preparation, workspace_publication_repository_receipt,"
            + " workspace_publication_attempt, workspace_publication_repository_provision,"
            + " workspace_generation_environment_receipt CASCADE");
    jdbc.update("INSERT INTO project VALUES ('project-1')");
    jdbc.update(
        "INSERT INTO pipeline_run VALUES"
            + " ('run-1','project-1','BUILD','SHARED_KERNEL_V2',repeat('a',64),NULL,'LOCAL','synthetic-checkpoint',repeat('b',64),'2026-12-11T00:00:00Z')");
    jdbc.update(
        "INSERT INTO validation_report VALUES"
            + " ('report-1','run-1','COMPLETE',repeat('a',64),'2026-12-11T00:00:00Z')");
  }

  private void publication() {
    jdbc.update(
        "INSERT INTO"
            + " workspace_publication_preparation(id,run_id,accepted_generation,accepted_checkpoint_kind,accepted_checkpoint_key,accepted_checkpoint_digest,accepted_checkpoint_completed_at,validation_report_id,validation_evidence_json,validation_evidence_digest,validation_report_updated_at,workspace_authority_owner,expected_repository_count)"
            + " VALUES"
            + " (?,'run-1',repeat('a',64),'LOCAL','synthetic-checkpoint',repeat('b',64),'2026-12-11T00:00:00Z','report-1','{}',encode(sha256(convert_to('{}','UTF8')),'hex'),'2026-12-11T00:00:00Z',?,1)",
        PREPARATION,
        UUID.randomUUID());
    jdbc.update(
        "INSERT INTO"
            + " workspace_publication_repository_receipt(id,preparation_id,repository_identity,repository_identity_digest,relative_worktree_path,publication_branch,provision_required,commit_message,commit_message_digest,committed_at)"
            + " VALUES"
            + " (?,?,'synthetic/repo',encode(sha256(convert_to('synthetic/repo','UTF8')),'hex'),'.','main',true,'synthetic',encode(sha256(convert_to('synthetic','UTF8')),'hex'),now())",
        RECEIPT,
        PREPARATION);
    jdbc.update(
        "UPDATE workspace_publication_preparation SET state='PREPARING',preparing_at=now() WHERE"
            + " id=?",
        PREPARATION);
  }

  @Test
  void preparedReceiptRequiresEveryGitObjectIdentity() {
    publication();
    assertThatThrownBy(
            () ->
                jdbc.update(
                    "UPDATE workspace_publication_repository_receipt SET"
                        + " state='PREPARED',has_changes=true,prepared_at=now() WHERE id=?",
                    RECEIPT))
        .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    jdbc.update(
        "UPDATE workspace_publication_repository_receipt SET"
            + " state='PREPARED',parent_commit_id=repeat('a',40),tree_id=repeat('b',40),commit_id=repeat('c',40),has_changes=true,prepared_at=now()"
            + " WHERE id=?",
        RECEIPT);
    assertThat(
            jdbc.queryForObject(
                "SELECT state FROM workspace_publication_repository_receipt WHERE id=?",
                String.class,
                RECEIPT))
        .isEqualTo("PREPARED");
  }

  @Test
  void provisionSettlementRequiresThePreparedRemoteIdentity() {
    publication();
    jdbc.update(
        "UPDATE workspace_publication_repository_receipt SET"
            + " state='PREPARED',parent_commit_id=repeat('a',40),tree_id=repeat('b',40),commit_id=repeat('c',40),has_changes=true,prepared_at=now()"
            + " WHERE id=?",
        RECEIPT);
    jdbc.update(
        "UPDATE workspace_publication_preparation SET state='PREPARED',prepared_at=now() WHERE"
            + " id=?",
        PREPARATION);
    jdbc.update(
        "INSERT INTO"
            + " workspace_publication_repository_provision(id,preparation_id,repository_receipt_id,provider,target_repository_identity,target_repository_identity_digest,idempotency_key)"
            + " VALUES"
            + " (?,?,?,'GITHUB','synthetic/repo',encode(sha256(convert_to('synthetic/repo','UTF8')),'hex'),'synthetic-idempotency')",
        PROVISION,
        PREPARATION,
        RECEIPT);
    jdbc.update(
        "UPDATE workspace_publication_repository_provision SET"
            + " state='DISPATCHED',dispatched_at=now() WHERE id=?",
        PROVISION);
    assertThatThrownBy(
            () ->
                jdbc.update(
                    "UPDATE workspace_publication_repository_provision SET"
                        + " state='PROVISIONED',settled_at=now(),remote_url='https://example.test/synthetic',remote_identity_digest=repeat('f',64)"
                        + " WHERE id=?",
                    PROVISION))
        .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    jdbc.update(
        "UPDATE workspace_publication_repository_provision SET"
            + " state='PROVISIONED',settled_at=now(),remote_url='https://example.test/synthetic',remote_identity_digest=target_repository_identity_digest"
            + " WHERE id=?",
        PROVISION);
  }

  private void environment() {
    jdbc.update(
        "INSERT INTO workspace_generation_attempt VALUES"
            + " (?,'run-1','SHARED_KERNEL_V2','ROLLED_BACK')",
        ATTEMPT);
    jdbc.update(
        "INSERT INTO"
            + " workspace_generation_environment_receipt(id,attempt_id,phase,receipt_kind,disposition,removed_roots_json,removed_roots_digest,evidence_json,evidence_digest)"
            + " VALUES"
            + " (?,?,'FINAL_CLEANUP','CLEANUP','PASSED','[]',repeat('a',64),'{}',repeat('b',64))",
        UUID.randomUUID(),
        ATTEMPT);
  }

  @Test
  void environmentEvidenceCannotBeUpdatedOrIndependentlyDeleted() {
    environment();
    assertThatThrownBy(
            () ->
                jdbc.update(
                    "DELETE FROM workspace_generation_environment_receipt WHERE attempt_id=?",
                    ATTEMPT))
        .isInstanceOf(org.springframework.dao.DataAccessException.class);
    assertThatThrownBy(
            () ->
                jdbc.update(
                    "UPDATE workspace_generation_environment_receipt SET evidence_json='[]' WHERE"
                        + " attempt_id=?",
                    ATTEMPT))
        .isInstanceOf(org.springframework.dao.DataAccessException.class);
  }

  @Test
  void authorizedRunCascadeCanDeleteItsEnvironmentReceipt() {
    environment();
    jdbc.update("DELETE FROM pipeline_run WHERE run_id='run-1'");
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM workspace_generation_environment_receipt", Integer.class))
        .isZero();
  }

  @Test
  void authorizedProjectCascadeCanDeleteItsEnvironmentReceipt() {
    environment();
    jdbc.update("DELETE FROM project WHERE id='project-1'");
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM workspace_generation_environment_receipt", Integer.class))
        .isZero();
  }
}
