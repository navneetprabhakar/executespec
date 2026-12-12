package com.navneet.executespec.arch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import jakarta.persistence.EntityManagerFactory;

import com.navneet.executespec.workspacegeneration.WorkspaceGenerationState;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.support.AbstractTestExecutionListener;

/** Explicit local-service alternative to the Docker boot smoke; always creates its own database. */
@Tag("integration")
@EnabledIfSystemProperty(named = "repair.postgres.url", matches = "jdbc:postgresql:.*")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("integration-test")
@DirtiesContext
@TestExecutionListeners(
    listeners = ExternalMigratedSchemaBootIntegrationTest.Cleanup.class,
    mergeMode = TestExecutionListeners.MergeMode.MERGE_WITH_DEFAULTS)
class ExternalMigratedSchemaBootIntegrationTest {
  static JdbcTemplate admin;
  static String database;
  static Path workspace;
  @Autowired EntityManagerFactory entityManagerFactory;
  @Autowired JdbcTemplate jdbc;
  @Autowired ConfigurableApplicationContext application;

  @Autowired com.navneet.executespec.execution.service.ExecutionRunCasUpdater launchTransitions;
  @Autowired org.springframework.transaction.PlatformTransactionManager transactions;

  @Test
  void installationIntentAndInvalidationAreGenerationBound() {
    var store =
        application.getBean(com.navneet.executespec.integration.slack.SlackInstallStore.class);
    String org = UUID.randomUUID().toString();
    var nonce = store.start(org, "synthetic");
    assertThat(store.consume(nonce, org)).isEqualTo("synthetic");
    assertThatThrownBy(() -> store.consume(nonce, org))
        .isInstanceOf(IllegalArgumentException.class);
    jdbc.update(
        "insert into org(id,name,domain_patterns,created_by_user_id)"
            + " values(?,'Fixture','example.invalid','synthetic')",
        org);
    Long id =
        jdbc.queryForObject(
            "insert into org_slack_integration(org_id,team_id,bot_token,generation)"
                + " values(?,'team','synthetic',1) returning id",
            Long.class,
            org);
    var observed =
        com.navneet.executespec.integration.slack.model.OrgSlackIntegration.builder()
            .orgId(org)
            .id(id)
            .build();
    store.invalidate(observed);
    assertThat(
            jdbc.queryForObject(
                "select count(*) from org_slack_integration where id=?", Integer.class, id))
        .isOne();
    observed.setGeneration(1);
    store.invalidate(observed);
    assertThat(
            jdbc.queryForObject(
                "select count(*) from org_slack_integration where id=?", Integer.class, id))
        .isZero();
  }

  @Test
  void inboundRestartTakesExactlyOnePendingRun() throws Exception {
    com.navneet.executespec.integration.InboundRecoveryFixture.verify(application, jdbc);
  }

  @Test
  void inboundLinkFailureRollsBackRunAndReceipt() {
    var store =
        application.getBean(com.navneet.executespec.integration.ReservedPipelineRunStore.class);
    String id = UUID.randomUUID().toString();
    var candidate =
        com.navneet.executespec.state.entity.PipelineRun.builder()
            .runId(id)
            .status("PLANNING")
            .build();
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                store.withLinkedRun(
                    id,
                    () -> {
                      jdbc.update(
                          "insert into"
                              + " integration_event_log(source_type,event_id,run_id,created_at)"
                              + " values('JIRA',?,?,now())",
                          id,
                          id);
                      throw new IllegalArgumentException("link failed");
                    },
                    () -> store.insert(candidate)))
        .hasStackTraceContaining("link failed");
    assertThat(
            jdbc.queryForObject(
                "select count(*) from pipeline_run where run_id=?", Integer.class, id))
        .isZero();
    assertThat(
            jdbc.queryForObject(
                "select count(*) from integration_event_log where run_id=?", Integer.class, id))
        .isZero();
  }

  @Test
  void refundRecoveryRollsBackIncompleteDocumentsAndNeverRepeatsMoneyOrMail() {
    com.navneet.executespec.billing.service.RefundDocumentFixture.verify(
        application, jdbc, transactions);
  }

  @Test
  void refundSettlementUsesOneLiveOwner() {
    var service =
        application.getBean(
            com.navneet.executespec.billing.service.BillingGatewayObligationService.class);
    var o =
        service.record(
            com.navneet.executespec.billing.entity.BillingGatewayObligation.builder()
                .kind("PRORATED_REFUND")
                .subscriptionId(UUID.randomUUID())
                .gateway("RAZORPAY")
                .gatewayRef("pay_test")
                .amountMinor(500L)
                .currency("INR")
                .idempotencyKey(UUID.randomUUID().toString())
                .build());
    var id = o.getId();
    var a = UUID.randomUUID();
    var b = UUID.randomUUID();
    assertThat(service.claimRefund(id, a)).isTrue();
    assertThat(service.claimRefund(id, b)).isFalse();
    jdbc.update(
        "update billing_gateway_obligation set refund_expiry=now()-interval '1 second' where id=?",
        id);
    assertThat(service.claimRefund(id, b)).isTrue();
    assertThat(service.finishRefund(id, a, "wrong", null)).isFalse();
    assertThat(service.finishRefund(id, b, "confirmed", null)).isTrue();
    assertThat(service.finishRefund(id, b, null, "late failure")).isFalse();
    assertThat(service.claimRefund(id, a)).isFalse();
  }

  @Test
  void gateTriggerQueuesBothActorProjectionsOnlyAtCommit() {
    String project = launchFixture("EXECUTING");
    String run = UUID.randomUUID().toString();
    jdbc.update(
        "insert into pipeline_run(run_id,status,run_mode,project_id,org_id,run_title)"
            + " values(?,'PLANNING','PATCH',?,?,'Test plan')",
        run,
        project,
        project);
    var tx = new org.springframework.transaction.support.TransactionTemplate(transactions);
    for (boolean rollback : java.util.List.of(true, false)) {
      tx.executeWithoutResult(
          status -> {
            jdbc.execute(
                "create temp table synthetic_gate(run_id text,decision_kind"
                    + " text,resolved_by_user_id text) on commit drop");
            jdbc.execute(
                "create trigger fixture after insert on synthetic_gate for each row execute"
                    + " function queue_plan_activity()");
            jdbc.update("insert into synthetic_gate values(?,'REJECT','fixture-admin')", run);
            if (rollback) status.setRollbackOnly();
          });
      assertThat(
              jdbc.queryForObject(
                  "select count(*) from plan_activity_delivery where run_id=? and"
                      + " payload->>'actorUserId'='fixture-admin' and payload->>'projectId'=?",
                  Integer.class,
                  run,
                  project))
          .isEqualTo(rollback ? 0 : 2);
    }
  }

  @Test
  void planProjectionRetriesOnlyRolledBackSurface() {
    var delivery = application.getBean(com.navneet.executespec.activity.PlanActivityDelivery.class);
    String run = UUID.randomUUID().toString();
    for (String surface : java.util.List.of("ACTIVITY", "AUDIT"))
      jdbc.update(
          "insert into plan_activity_delivery(run_id,surface,payload)"
              + " values(?,?,jsonb_build_object('runId',?::text,'decision','APPROVE'))",
          run,
          surface,
          run);
    var calls = new java.util.ArrayList<String>();
    delivery.drain(
        run,
        (event, surface) -> {
          assertThat(event.runId()).isEqualTo(run);
          calls.add(surface.name());
          if (surface.name().equals("ACTIVITY")) throw new IllegalStateException();
        });
    assertThat(calls).containsExactlyInAnyOrder("ACTIVITY", "AUDIT");
    assertThat(jdbc.update("update plan_activity_delivery set retry_at=now() where run_id=?", run))
        .isOne();
    calls.clear();
    for (int i = 0; i < 2; i++) delivery.drain(run, (event, surface) -> calls.add(surface.name()));
    assertThat(calls).containsExactly("ACTIVITY");
  }

  @Test
  void expiredRenderCannotCommitSurfaceEvenIfItStartedWhileOwned() {
    var repo =
        application.getBean(com.navneet.executespec.previewrender.PreviewRenderJobRepository.class);
    var id = UUID.randomUUID();
    jdbc.update(
        "insert into preview_render_job(id,run_id,status,lease_owner,lease_expires_at) values"
            + " (?,?,'RENDERING','current',now()+interval '1 minute')",
        id,
        id.toString());
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                repo.underLease(
                    id,
                    "old",
                    () -> {
                      throw new AssertionError();
                    }))
        .hasRootCauseInstanceOf(IllegalStateException.class);
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                repo.underLease(
                    id,
                    "current",
                    () ->
                        jdbc.update(
                            "update preview_render_job set surfaces_rendered=1,"
                                + " lease_expires_at=now()-interval '1 second' where id=?",
                            id)))
        .hasRootCauseInstanceOf(IllegalStateException.class);
    assertThat(
            jdbc.queryForObject(
                "select surfaces_rendered from preview_render_job where id=?", Integer.class, id))
        .isZero();
  }

  @Test
  void erasureOwnershipRejectsNewRunAndOldSettlementUntilTombstoned() {
    var store =
        application.getBean(com.navneet.executespec.compliance.ErasureObligationStore.class);
    String actor = UUID.randomUUID().toString();
    String insert =
        "insert into pipeline_run(run_id,status,run_mode,created_by_user_id) values"
            + " (?,'COMPLETE','PATCH',?)";
    jdbc.update(insert, actor, actor);
    var old = store.begin(actor);
    var owner = store.begin(actor);
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> jdbc.update(insert, UUID.randomUUID().toString(), actor))
        .hasStackTraceContaining("Run erasure in progress");
    assertThat(store.clearObligation(actor, owner)).isFalse();
    assertThat(store.softDeleteTerminal(actor)).isOne();
    assertThat(store.clearObligation(actor, old)).isFalse();
    assertThat(store.clearObligation(actor, owner)).isTrue();
    assertThat(jdbc.update(insert, UUID.randomUUID().toString(), actor)).isOne();
  }

  @Test
  void ciClaimBindsTheRunInsideTheInitialInsert() {
    com.navneet.executespec.project.pr.CiDeliveryFixture.verify(application, jdbc);
  }

  @Test
  void detachedPollCannotOverwriteCiReservationOrMergedWebhook() {
    var rows =
        application.getBean(com.navneet.executespec.project.pr.PullRequestRecordRepository.class);
    var pr =
        rows.saveAndFlush(
            com.navneet.executespec.project.pr.PullRequestRecord.builder()
                .repoFullName("synthetic/fixture")
                .prNumber(11)
                .runId("synthetic-run")
                .prUrl("https://example.test/pull/11")
                .build());
    var stale = rows.findById(pr.getId()).orElseThrow();
    jdbc.update("update pull_request_record set ci_auto_fix_attempts=1 where id=?", pr.getId());
    pr.setStatus(com.navneet.executespec.project.pr.PullRequestRecord.Status.MERGED);
    rows.saveAndFlush(pr);
    stale.setStatus(com.navneet.executespec.project.pr.PullRequestRecord.Status.CLOSED);
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> rows.saveAndFlush(stale))
        .isInstanceOf(org.springframework.dao.OptimisticLockingFailureException.class);
    var current = rows.findById(pr.getId()).orElseThrow();
    assertThat(current.getCiAutoFixAttempts()).isOne();
    assertThat(current.getStatus().name()).isEqualTo("MERGED");
  }

  @Test
  void cleanupReceiptSurvivesImageFailureAndBlocksPrefixCollision() throws Exception {
    var tx = new org.springframework.transaction.support.TransactionTemplate(transactions);
    var rows =
        application.getBean(com.navneet.executespec.state.repository.DeploymentRepository.class);
    var cloud = org.mockito.Mockito.mock(com.navneet.executespec.deployment.CloudRunClient.class);
    var registry =
        org.mockito.Mockito.mock(com.navneet.executespec.deployment.ArtifactRegistryClient.class);
    var manager =
        org.springframework.orm.jpa.SharedEntityManagerCreator.createSharedEntityManager(
            entityManagerFactory);
    var resources =
        new com.navneet.executespec.deployment.DeploymentResources(
            rows,
            jdbc,
            manager,
            new com.navneet.executespec.deployment.DeploymentProperties(
                false, "synthetic", "region", null, null, 1, null, null, null, null, null),
            cloud,
            registry);
    var row =
        com.navneet.executespec.state.entity.Deployment.create(
            "test-run",
            "v1",
            com.navneet.executespec.state.entity.Deployment.DeployStrategy.UNKNOWN,
            "img",
            "demo-fixture",
            "synthetic",
            "region",
            1);
    row.markLive("https://fixture.example.test", "r1");
    tx.executeWithoutResult(status -> resources.register(row));
    tx.executeWithoutResult(status -> resources.request(row, false));
    org.mockito.Mockito.when(cloud.servingRevision("demo-fixture"))
        .thenReturn(java.util.Optional.of("r1"));
    org.mockito.Mockito.when(registry.fullImageUri("v1")).thenReturn("img");
    tx.executeWithoutResult(
        status -> {
          try {
            resources.settleService(row);
          } catch (Exception e) {
            throw new IllegalStateException(e);
          }
        });
    org.mockito.Mockito.doThrow(new IllegalStateException("synthetic failure"))
        .when(cloud)
        .deleteImage("img");
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                tx.executeWithoutResult(
                    status -> {
                      try {
                        resources.settleImage(row);
                      } catch (Exception e) {
                        throw new IllegalStateException(e);
                      }
                    }))
        .hasRootCauseMessage("synthetic failure");
    var retry = rows.findById(row.getId()).orElseThrow();
    assertThat(retry.isCleanupServiceSettled()).isTrue();
    assertThat(retry.getStatus().name()).isEqualTo("CLEANING_UP");
    row.setRunId("different-run");
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> tx.executeWithoutResult(status -> resources.register(row)))
        .hasMessageContaining("collision");
  }

  @Test
  void rendererRollbackLeavesCreditAndOutstandingInvoice() {
    var ownerOrg = launchFixture("EXECUTING");
    var id = UUID.randomUUID();
    var topups =
        application.getBean(com.navneet.executespec.billing.repository.RunTopupRepository.class);
    var queue =
        application.getBean(com.navneet.executespec.billing.service.TopupInvoiceQueue.class);
    var tx = new org.springframework.transaction.support.TransactionTemplate(transactions);
    tx.executeWithoutResult(
        status -> {
          jdbc.update(
              "insert into run_topup(id, org_id, quantity, remaining, source, gateway_order_id,"
                  + " amount_paid_inr) values (?,?,5,0,'AI_CREDIT_PURCHASE','order_fixture',500)",
              id,
              ownerOrg);
          assertThat(topups.findById(id).orElseThrow().getStatus()).isEqualTo("PENDING");
          assertThat(
                  topups.markPendingPurchaseCredited(
                      "order_fixture", "payment_fixture", java.time.Instant.now()))
              .isOne();
          var active = topups.findById(id).orElseThrow();
          assertThat(active.getStatus()).isEqualTo("CREDITED");
          queue.enqueue(active, "payment_fixture", "RAZORPAY", 500);
        });
    var renderer =
        org.mockito.Mockito.mock(com.navneet.executespec.billing.service.InvoiceService.class);
    org.mockito.Mockito.when(
            renderer.generateTopupInvoice(
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.anyString()))
        .thenAnswer(
            call -> {
              jdbc.update("update run_topup set status='PENDING' where id=?", id);
              throw new IllegalStateException("synthetic render failure");
            });
    new com.navneet.executespec.billing.service.TopupInvoiceQueue(
            jdbc, transactions, topups, renderer)
        .drain();
    assertThat(topups.findById(id).orElseThrow().getStatus()).isEqualTo("CREDITED");
    assertThat(
            jdbc.queryForObject(
                "select attempts from topup_invoice_work where topup_id=? and state='PENDING'",
                Integer.class,
                id))
        .isOne();
    // Redelivery after renderer rollback must lose the original purchase CAS.
    tx.executeWithoutResult(
        status ->
            assertThat(
                    topups.markPendingPurchaseCredited(
                        "order_fixture", "payment_fixture", java.time.Instant.now()))
                .isZero());
    jdbc.update(
        "insert into app_user(id,email,first_name,last_name,password_hash,status,tier,org_id)"
            + " values(?,?,'Synthetic','Fixture','synthetic','ACTIVE','PRO',?)",
        ownerOrg,
        ownerOrg + "@example.test",
        ownerOrg);
    var invoiceId = UUID.randomUUID();
    var recovered =
        org.mockito.Mockito.mock(com.navneet.executespec.billing.service.InvoiceService.class);
    org.mockito.Mockito.when(
            recovered.generateTopupInvoice(
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.eq("payment_fixture")))
        .thenAnswer(
            call -> {
              jdbc.update(
                  "insert into"
                      + " invoice(id,invoice_number,financial_year,sequence_in_year,user_id,org_id,topup_id,invoice_type,status,currency,subtotal,total_amount,invoice_date,gateway_payment_id)"
                      + " values(?,?,'2627',1,?,?,?,'TOPUP','PAID','INR',500,500,current_date,'payment_fixture')",
                  invoiceId,
                  invoiceId.toString().substring(0, 18),
                  ownerOrg,
                  ownerOrg,
                  id);
              return com.navneet.executespec.billing.entity.Invoice.builder()
                  .id(invoiceId)
                  .currency("INR")
                  .totalAmount(500L)
                  .build();
            });
    jdbc.update("update topup_invoice_work set retry_at=now() where topup_id=?", id);
    var replacement =
        new com.navneet.executespec.billing.service.TopupInvoiceQueue(
            jdbc, transactions, topups, recovered);
    replacement.drain();
    replacement.drain();
    assertThat(
            jdbc.queryForObject(
                "select invoice_id from topup_invoice_work where topup_id=? and state='ISSUED'",
                UUID.class,
                id))
        .isEqualTo(invoiceId);
    assertThat(
            jdbc.queryForObject("select count(*) from invoice where topup_id=?", Integer.class, id))
        .isOne();
    assertThat(topups.findById(id).orElseThrow().getStatus()).isEqualTo("CREDITED");
    org.mockito.Mockito.verify(recovered)
        .generateTopupInvoice(
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.isNull(),
            org.mockito.ArgumentMatchers.eq("payment_fixture"));
  }

  @Test
  void replacementOwnerCanRecoverNoCheckpointAfterPriorClaim() throws Exception {
    recoverAfterClaim(false);
  }

  @Test
  void replacementOwnerReconcilesInterruptedArchiveFromAnotherJvm() throws Exception {
    recoverAfterClaim(true);
  }

  private void recoverAfterClaim(boolean interrupted) throws Exception {
    var attempts =
        application.getBean(
            com.navneet.executespec.workspacegeneration.WorkspaceGenerationAttemptRepository.class);
    var service =
        application.getBean(
            com.navneet.executespec.workspacegeneration.WorkspaceGenerationRecoveryService.class);
    String runId = UUID.randomUUID().toString();
    String protocol = "SHARED_KERNEL_V2";
    Path persistedWorkspace = workspace.resolve(runId);
    UUID attemptId = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO pipeline_run(run_id,status,run_mode,build_protocol_version)"
            + " VALUES (?,'WORKING','BUILD',?)",
        runId,
        protocol);
    jdbc.update(
        "INSERT INTO agent_task(task_id,run_id,status,recovery_attempt,started_at)"
            + " VALUES (?,?,'WORKING',0,NOW())",
        runId.substring(0, 8) + "_T1",
        runId);
    jdbc.update(
        "INSERT INTO workspace_generation_attempt(id,run_id,task_id,task_index,attempt_number,"
            + "attempt_kind,state,workspace_root,authority_digest,task_contract_digest,"
            + "build_protocol_version,verification_command_protocol_version,created_at,updated_at)"
            + " VALUES (?,?,'T1',0,1,'BUILD_TASK','ADMITTED',?,repeat('1',64),"
            + "repeat('2',64),?,?,NOW(),NOW())",
        attemptId,
        runId,
        persistedWorkspace.toAbsolutePath().normalize().toString(),
        protocol,
        "SHARED_KERNEL_V2".equals(protocol) ? 2 : 1);

    var steps =
        application.getBean(
            com.navneet.executespec.workspacegeneration.WorkspaceGenerationStepStore.class);
    var kind =
        com.navneet.executespec.workspacegeneration.WorkspaceGenerationStepStore.Kind
            .BEFORE_ARCHIVE_UPLOAD;
    if (interrupted) {
      Files.createDirectories(persistedWorkspace);
      Files.writeString(persistedWorkspace.resolve("baseline.txt"), "synthetic");
      for (var args :
          java.util.List.of(
              java.util.List.of("git", "init", "-b", "main"),
              java.util.List.of("git", "add", "baseline.txt"),
              java.util.List.of(
                  "git",
                  "-c",
                  "user.name=Fixture",
                  "-c",
                  "user.email=fixture@example.invalid",
                  "-c",
                  "commit.gpgsign=false",
                  "commit",
                  "-m",
                  "baseline"))) {
        var git =
            new ProcessBuilder(args).directory(persistedWorkspace.toFile()).inheritIO().start();
        assertThat(git.waitFor()).isZero();
      }
      var generation =
          new com.navneet.executespec.integration.CorrectionWorkspaceTransaction()
              .captureGeneration(persistedWorkspace);
      steps.recordIntent(
          attemptId,
          kind,
          "before",
          generation,
          null,
          java.util.Map.of("objectKey", "test/" + runId + "/before.tar.gz"));
      var writer =
          new ProcessBuilder(
                  Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                  "-cp",
                  System.getProperty(
                      "surefire.test.class.path", System.getProperty("java.class.path")),
                  com.navneet.executespec.workspacegeneration.InterruptedArchiveWriter.class
                      .getName(),
                  workspace.toString(),
                  runId)
              .inheritIO()
              .start();
      try {
        assertThat(writer.waitFor(45, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(writer.exitValue()).isZero();
      } finally {
        if (writer.isAlive()) writer.destroyForcibly();
      }
      assertThat(steps.incomplete(attemptId, kind)).hasSize(1);
    }
    var token = UUID.randomUUID();
    jdbc.update(
        "insert into"
            + " run_workspace_authority(run_id,authority_type,owner_token,lease_expires_at,heartbeat_at)"
            + " values(?,'RECOVERY',?,now()+interval '10 minutes',now())",
        runId,
        token);
    new org.springframework.transaction.support.TransactionTemplate(transactions)
        .executeWithoutResult(
            status ->
                assertThat(
                        attempts.claimRecovery(
                            attemptId,
                            WorkspaceGenerationState.ADMITTED,
                            WorkspaceGenerationState.ROLLING_BACK,
                            token,
                            UUID.randomUUID(),
                            java.time.Instant.now()))
                    .isOne());
    jdbc.update("delete from run_workspace_authority where run_id=?", runId);
    service.recoverRunOrThrow(runId);
    assertThat(
            jdbc.queryForObject(
                "select state from workspace_generation_attempt where id=?",
                String.class,
                attemptId))
        .isEqualTo("ROLLED_BACK");
    if (interrupted) {
      var receipt = steps.find(attemptId, kind, "before").orElseThrow();
      assertThat(receipt.state().name()).isEqualTo("VERIFIED");
      assertThat(receipt.artifactDigest())
          .isEqualTo(Files.readString(workspace.resolve(runId + ".digest")));
      assertThat(receipt.storageGeneration()).isEqualTo("sha256:" + receipt.artifactDigest());
      assertThat(receipt.objectKey()).startsWith("local-generation://");
      assertThat(steps.incomplete(attemptId, kind)).isEmpty();
    }
    assertThat(attempts.findFirstUnresolvedByRunId(runId)).isEmpty();
  }

  @Test
  void subscriptionWriterCannotOverwriteNewerEntitlement() {
    var repo =
        application.getBean(
            com.navneet.executespec.billing.repository.BillingSubscriptionRepository.class);
    var id = UUID.randomUUID();
    var actor = id.toString();
    jdbc.update(
        "insert into app_user(id,email,first_name,last_name,password_hash,status)"
            + " values(?,?,'Synthetic','Fixture','synthetic','ACTIVE')",
        actor,
        actor + "@example.test");
    jdbc.update(
        "insert into billing_subscription(id,user_id,billing_plan_id,status) select ?,?,id,'ACTIVE'"
            + " from billing_plan limit 1",
        id,
        actor);
    assertThat(repo.findOtherLiveByUserId(actor, null)).hasSize(1);
    assertThat(repo.findOtherLiveByUserId(actor, id)).isEmpty();
    jdbc.update(
        "update billing_subscription set status='CANCELLED',current_period_end=now()+interval '2"
            + " days' where id=?",
        id);
    assertThat(repo.findOtherLiveByUserId(actor, null)).hasSize(1);
    jdbc.update(
        "update billing_subscription set status='ACTIVE',current_period_end=null where id=?", id);
    var previous = repo.findById(id).orElseThrow();
    var current = repo.findById(id).orElseThrow();
    current.setStatus("CANCELLED");
    repo.saveAndFlush(current);
    previous.setStatus("PAST_DUE");
    assertThatThrownBy(() -> repo.saveAndFlush(previous))
        .isInstanceOf(org.springframework.dao.OptimisticLockingFailureException.class);
    assertThat(repo.findById(id).orElseThrow().getStatus()).isEqualTo("CANCELLED");
    var outer = new org.springframework.transaction.support.TransactionTemplate(transactions);
    var other = new org.springframework.transaction.support.TransactionTemplate(transactions);
    other.setPropagationBehavior(
        org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    outer.executeWithoutResult(
        status -> {
          assertThat(repo.tryEntitlementLock(actor)).isTrue();
          other.executeWithoutResult(inner -> assertThat(repo.tryEntitlementLock(actor)).isFalse());
        });
    other.executeWithoutResult(inner -> assertThat(repo.tryEntitlementLock(actor)).isTrue());
  }

  @Test
  void activationReceiptsSerializePaymentsAndRejectUnboundReplays() {
    var repo =
        application.getBean(
            com.navneet.executespec.billing.repository.BillingSubscriptionRepository.class);
    var sequencing =
        application.getBean(
            com.navneet.executespec.billing.service.BillingWebhookSequencingService.class);
    var id = UUID.randomUUID();
    var sub =
        com.navneet.executespec.billing.entity.BillingSubscription.builder()
            .id(id)
            .userId(id.toString())
            .paymentGateway("STRIPE")
            .build();
    var other = subForPaymentTest(sub.getUserId());
    var tx = new org.springframework.transaction.support.TransactionTemplate(transactions);
    tx.setPropagationBehavior(
        org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    tx.executeWithoutResult(
        first -> {
          assertThat(
                  com.navneet.executespec.billing.service.EntitlementTransitionPolicy.tryAcquire(
                      repo, sub))
              .isTrue();
          assertThat(sequencing.claimActivation("STRIPE", id + "-1", sub)).isTrue();
          tx.executeWithoutResult(
              second ->
                  assertThat(
                          com.navneet.executespec.billing.service.EntitlementTransitionPolicy
                              .tryAcquire(repo, other))
                      .isFalse());
        });
    tx.executeWithoutResult(
        second -> {
          assertThat(
                  com.navneet.executespec.billing.service.EntitlementTransitionPolicy.tryAcquire(
                      repo, other))
              .isTrue();
          assertThat(sequencing.claimActivation("STRIPE", id + "-2", other)).isTrue();
        });
    assertThat(sequencing.claimActivation("STRIPE", id + "-1", sub)).isFalse();
    assertThatThrownBy(() -> sequencing.claimActivation("STRIPE", id + "-1", other))
        .isInstanceOf(
            com.navneet.executespec.billing.exception.UnresolvedWebhookDependencyException.class);
    assertThatThrownBy(() -> sequencing.claimActivation("STRIPE", "", sub))
        .isInstanceOf(
            com.navneet.executespec.billing.exception.UnresolvedWebhookDependencyException.class);
    jdbc.update(
        "insert into billing_activation_claim(id,gateway,claim_key) values(?,'STRIPE',?)",
        id.toString(),
        id + "-old");
    assertThatThrownBy(() -> sequencing.claimActivation("STRIPE", id + "-old", sub))
        .isInstanceOf(
            com.navneet.executespec.billing.exception.UnresolvedWebhookDependencyException.class);
  }

  private static com.navneet.executespec.billing.entity.BillingSubscription subForPaymentTest(
      String actor) {
    return com.navneet.executespec.billing.entity.BillingSubscription.builder()
        .id(UUID.randomUUID())
        .userId(actor)
        .paymentGateway("STRIPE")
        .build();
  }

  @Test
  void periodEndDefersContestedUserAndSettlesOnNextSweep() {
    var scheduler =
        application.getBean(
            com.navneet.executespec.billing.scheduler.PeriodEndDowngradeScheduler.class);
    var repo =
        application.getBean(
            com.navneet.executespec.billing.repository.BillingSubscriptionRepository.class);
    var id = UUID.randomUUID();
    String actor = id.toString();
    jdbc.update(
        "insert into app_user(id,email,first_name,last_name,password_hash,status,tier)"
            + " values(?,?,'Synthetic','Fixture','synthetic','ACTIVE','PRO')",
        actor,
        actor + "@example.test");
    jdbc.update(
        "insert into billing_subscription(id,user_id,billing_plan_id,status,current_period_end)"
            + " select ?,?,id,'CANCELLED',now()-interval '1 day' from billing_plan limit 1",
        id,
        actor);
    new org.springframework.transaction.support.TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              assertThat(repo.tryEntitlementLock("user:" + actor)).isTrue();
              scheduler.handlePeriodEndDowngrades();
              assertThat(
                      jdbc.queryForObject(
                          "select tier from app_user where id=?", String.class, actor))
                  .isEqualTo("PRO");
              assertThat(repo.findById(id).orElseThrow().getStatus()).isEqualTo("CANCELLED");
            });
    scheduler.handlePeriodEndDowngrades();
    assertThat(jdbc.queryForObject("select tier from app_user where id=?", String.class, actor))
        .isEqualTo("FREE");
    assertThat(repo.findById(id).orElseThrow().getStatus()).isEqualTo("DOWNGRADED");
  }

  @Test
  void automaticWebhookRecoveryIsBoundedAndPreservesProcessedAudit() {
    var repo =
        application.getBean(
            com.navneet.executespec.billing.repository.BillingWebhookEventRepository.class);
    var router =
        org.mockito.Mockito.mock(
            com.navneet.executespec.billing.gateway.PaymentGatewayRouter.class);
    var worker =
        new com.navneet.executespec.billing.service.BillingDeliveryRecovery(
            repo,
            application.getBean(com.navneet.executespec.billing.service.BillingService.class),
            router,
            jdbc,
            transactions);
    String id = UUID.randomUUID().toString();
    repo.admit("STRIPE", id, "invoice.paid", "{}");
    repo.admit(
        "STRIPE",
        id + "-missing",
        "invoice.paid",
        new com.fasterxml.jackson.databind.ObjectMapper()
            .createObjectNode()
            .set("data", missingSubscriptionPayload())
            .toString());
    jdbc.update(
        "insert into webhook_event_log(gateway,event_id,event_type,processing_status)"
            + " values('STRIPE',?,'invoice.paid','FAILED')",
        id);
    jdbc.update(
        "update billing_webhook_event set retry_after=now() where event_id in (?,?)",
        id,
        id + "-missing");
    worker.retry();
    assertThat(
            jdbc.queryForObject(
                "select processed from billing_webhook_event where event_id=?", Boolean.class, id))
        .isFalse();
    org.mockito.Mockito.when(router.isStripeEnabled()).thenReturn(true);
    worker.retry();
    worker.retry();
    assertThat(
            jdbc.queryForObject(
                "select processed from billing_webhook_event where event_id=?", Boolean.class, id))
        .isTrue();
    assertThat(
            jdbc.queryForObject(
                "select retry_count from billing_webhook_event where event_id=?",
                Integer.class,
                id + "-missing"))
        .isOne();
    jdbc.update("update webhook_event_log set processing_status='FAILED' where event_id=?", id);
    assertThat(
            jdbc.queryForObject(
                "select processing_status from webhook_event_log where event_id=?",
                String.class,
                id))
        .isEqualTo("PROCESSED");
  }

  private static com.fasterxml.jackson.databind.JsonNode missingSubscriptionPayload() {
    var data = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
    data.putObject("object").put("subscription", "missing-fixture");
    return data;
  }

  @Test
  void failedWebhookReplayUsesTheOriginalReceiptAndCommitsOnce() {
    var recorder =
        application.getBean(
            com.navneet.executespec.billing.service.BillingWebhookEventRecorder.class);
    var tx =
        new org.springframework.transaction.support.TransactionTemplate(
            application.getBean(org.springframework.transaction.PlatformTransactionManager.class));
    String id = java.util.UUID.randomUUID().toString();
    var receipt =
        tx.execute(
            status -> {
              var first = recorder.recordStart("STRIPE", id, "invoice.paid", "{}").orElseThrow();
              recorder.markProcessed(first);
              status.setRollbackOnly();
              return first.getId();
            });
    tx.executeWithoutResult(
        status -> {
          var retry = recorder.recordStart("STRIPE", id, "invoice.paid", "{}").orElseThrow();
          assertThat(retry.getId()).isEqualTo(receipt);
          recorder.markProcessed(retry);
        });
    tx.executeWithoutResult(
        status -> assertThat(recorder.recordStart("STRIPE", id, "invoice.paid", "{}")).isEmpty());
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                tx.executeWithoutResult(
                    status -> recorder.recordStart("STRIPE", id, "invoice.paid", "[]")))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void codePublicationLocksOwnershipAndRetrievalRequiresTheObservedGeneration() {
    var chunks = application.getBean(com.navneet.executespec.project.rag.CodeChunkStore.class);
    var states = application.getBean(com.navneet.executespec.project.rag.CodeIndexStateStore.class);
    var repo = UUID.randomUUID();
    String project = launchFixture("EXECUTING");
    jdbc.update(
        "INSERT INTO project_repo(id,scope,owner_user_id,github_repo_full_name,github_owner) VALUES"
            + " (?,'USER',?,'fixture/code','fixture')",
        repo,
        project);
    var lease =
        states
            .tryAcquire(project, repo, "a", "owner", java.time.Duration.ofMinutes(1))
            .orElseThrow();
    float[] vector = new float[1536];
    vector[0] = 1;
    var tx =
        new org.springframework.transaction.support.TransactionTemplate(
            application.getBean(org.springframework.transaction.PlatformTransactionManager.class));
    tx.executeWithoutResult(
        ignored -> {
          chunks.replaceFileChunks(
              lease,
              "fixture/code",
              "File.java",
              "sha",
              java.util.List.of(
                  new com.navneet.executespec.project.rag.ChunkingService.Chunk(0, "fixture", 1)),
              java.util.List.of(vector));
          try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var competing =
                executor.submit(
                    () ->
                        tx.executeWithoutResult(
                            other -> {
                              jdbc.execute("SET LOCAL lock_timeout='250ms'");
                              jdbc.update(
                                  "UPDATE project_code_index_state SET lease_token=lease_token+1"
                                      + " WHERE repo_id=?",
                                  repo);
                            }));
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> competing.get(3, java.util.concurrent.TimeUnit.SECONDS))
                .hasRootCauseInstanceOf(org.postgresql.util.PSQLException.class)
                .hasStackTraceContaining("lock timeout");
          }
        });
    assertThat(chunks.nearest(project, repo.toString(), vector, 1)).isEmpty();
    jdbc.update(
        "UPDATE project_code_index_state SET status='READY',coverage_percent=100 WHERE repo_id=?",
        repo);
    var observed = chunks.readyGeneration(project, repo.toString(), "a").orElseThrow();
    assertThat(chunks.nearest(observed, vector, 1)).hasSize(1);
    jdbc.update(
        "UPDATE project_code_index_state SET lease_token=lease_token+1 WHERE repo_id=?", repo);
    assertThat(chunks.nearest(observed, vector, 1)).isEmpty();
    assertThat(chunks.readyGeneration(project, repo.toString(), "b")).isEmpty();
  }

  @Test
  void vmExpiryAndTeardownAreFencedAgainstStaleOwners() {
    var registry =
        application.getBean(
            com.navneet.executespec.deployment.preview.vm.PreviewRegistryRepository.class);
    String id = UUID.randomUUID().toString();
    jdbc.update(
        """
INSERT INTO preview_registry(id,execution_id,url,vm_id,vm_ip,status,expires_at)
VALUES (?,?,'https://example.test','fixture','192.0.2.1','unhealthy',now()-interval '1 minute')
""",
        id,
        id);
    var first = UUID.randomUUID();
    var second = UUID.randomUUID();
    assertThat(registry.claimExtension(id, first)).isOne();
    assertThat(registry.claimExtension(id, second)).isZero();
    assertThat(registry.claimTeardown(id, second, false)).isZero();
    assertThat(registry.finishExtension(id, first, 10)).isOne();
    assertThat(registry.claimTeardown(id, second, false)).isZero();
    assertThat(registry.claimExtension(id, first)).isOne();
    assertThat(registry.claimTeardown(id, second, true)).isOne();
    assertThat(registry.finishExtension(id, first, 10)).isZero();
    assertThat(registry.retryTeardown(id, second)).isOne();
    assertThat(registry.claimTeardown(id, first, false)).isZero();
    jdbc.update(
        "UPDATE preview_registry SET operation_until=now()-interval '1 second' WHERE id=?", id);
    assertThat(registry.reapable(org.springframework.data.domain.PageRequest.of(0, 100)))
        .extracting(row -> row.getId())
        .contains(id);
    assertThat(registry.claimTeardown(id, first, false)).isOne();
    assertThat(registry.completeTeardown(id, second)).isZero();
    assertThat(registry.finishDeploy(id, "active", true, 8080, 3)).isZero();
    assertThat(registry.completeTeardown(id, first)).isOne();
    assertThat(registry.claimTeardown(id, second, true)).isZero();
  }

  @Test
  void workspaceDeletionRequiresUnheldRunAndExistingArchive() {
    var store =
        org.mockito.Mockito.mock(com.navneet.executespec.deployment.GcsWorkspaceStore.class);
    var guard =
        new com.navneet.executespec.deployment.WorkspaceDeletionGuard(
            new com.navneet.executespec.deployment.WorkspaceLockService(), jdbc, store);
    String id = UUID.randomUUID().toString();
    jdbc.update(
        """
INSERT INTO pipeline_run(run_id,status,run_mode,completed_at,gcs_workspace_key,gcs_archived_at)
  VALUES (?,'COMPLETE','PATCH',now()-interval '60 days','synthetic',now())
""",
        id);
    var tx =
        new org.springframework.transaction.support.TransactionTemplate(
            application.getBean(org.springframework.transaction.PlatformTransactionManager.class));
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    java.util.function.BooleanSupplier attempt =
        () ->
            tx.execute(status -> guard.deleteIfSafe(id, false, () -> calls.incrementAndGet() > 0));
    assertThat(attempt.getAsBoolean()).isFalse();
    org.mockito.Mockito.when(store.exists("synthetic")).thenReturn(true);
    jdbc.update(
        """
INSERT INTO run_workspace_authority(run_id,authority_type,owner_token,lease_expires_at,heartbeat_at,updated_at)
VALUES (?,'RECOVERY',gen_random_uuid(),now()+interval '1 minute',now(),now())
""",
        id);
    assertThat(attempt.getAsBoolean()).isFalse();
    jdbc.update("DELETE FROM run_workspace_authority WHERE run_id=?", id);
    assertThat(attempt.getAsBoolean()).isTrue();
    String held = UUID.randomUUID().toString();
    jdbc.update(
        """
INSERT INTO pipeline_run(run_id,status,run_mode,build_protocol_version,build_protocol_disposition,
    completed_at,gcs_workspace_key,gcs_archived_at)
VALUES (?,'COMPLETE','BUILD','LEGACY_UNKNOWN','MISSING_EVIDENCE',now()-interval '60 days','synthetic',now())
""",
        held);
    boolean refused =
        tx.execute(status -> guard.deleteIfSafe(held, false, () -> calls.incrementAndGet() > 0));
    assertThat(refused).isFalse();
    assertThat(calls.get()).isOne();
  }

  @Test
  void architecturePolicySurvivesCoalescingAndWorkerReload() {
    var store =
        application.getBean(com.navneet.executespec.codeintel.ProjectArchitectureJobStore.class);
    for (var policy : com.navneet.executespec.codeintel.ArchitectureBudget.values()) {
      String id = launchFixture("EXECUTING");
      jdbc.update(
          """
          INSERT INTO app_user (id,email,first_name,last_name,password_hash,status,org_id)
          VALUES (?,?,'Map','Owner','synthetic','ACTIVE',?)
          """,
          id,
          id + "@example.test",
          id);
      var job =
          store.createOrGet(
              UUID.randomUUID(),
              policy,
              id,
              id,
              id,
              null,
              "GEMINI",
              "repo",
              "project",
              java.time.Duration.ofHours(2));
      var replay =
          store.createOrGet(
              UUID.randomUUID(),
              com.navneet.executespec.codeintel.ArchitectureBudget.STANDARD_V1,
              id,
              id,
              id,
              null,
              "GEMINI",
              "repo",
              "project",
              java.time.Duration.ofHours(2));
      assertThat(replay.id()).isEqualTo(job.id());
      var budget = store.get(job.id()).orElseThrow().budgetPolicy().limits();
      assertThat(budget.maxTotalTokens())
          .isEqualTo(
              policy == com.navneet.executespec.codeintel.ArchitectureBudget.CONFIRMED_V1
                  ? 1_000_000L
                  : 1_120_000L);
      assertThat(budget.maxProviderCalls()).isEqualTo(64);
      assertThat(budget.maxCostUsd()).isEqualByComparingTo("10");
    }
  }

  @Test
  void chatReservesLastTurnAndFencesLateReplies() throws Exception {
    var runs =
        application.getBean(com.navneet.executespec.state.repository.PipelineRunRepository.class);
    String id = UUID.randomUUID().toString();
    jdbc.update(
        "INSERT INTO pipeline_run(run_id,status,run_mode) VALUES (?,'COMPLETE','PATCH')", id);
    var first = UUID.randomUUID();
    var second = UUID.randomUUID();
    try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      var start = new java.util.concurrent.CountDownLatch(1);
      var a =
          pool.submit(
              () -> {
                start.await();
                return runs.reserveChat(id, "COMPLETE", null, first);
              });
      var b =
          pool.submit(
              () -> {
                start.await();
                return runs.reserveChat(id, "COMPLETE", null, second);
              });
      start.countDown();
      assertThat(a.get() + b.get()).isOne();
    }
    jdbc.update(
        "UPDATE pipeline_run SET chat_turn_until=now()-interval '1 second',run_title='new title'"
            + " WHERE run_id=?",
        id);
    var replacement = UUID.randomUUID();
    assertThat(runs.reserveChat(id, "COMPLETE", null, replacement)).isOne();
    assertThat(runs.appendChatMessage(id, "user", "blocked")).isZero();
    assertThat(runs.releaseChat(id, first)).isZero();
    assertThat(runs.finishChat(id, "COMPLETE", null, second, "[]", 0)).isZero();
    String pair =
        "[{\"role\":\"user\",\"content\":\"hello\"},{\"role\":\"assistant\",\"content\":\"hi\"}]";
    assertThat(runs.finishChat(id, "COMPLETE", null, replacement, pair, 2)).isOne();
    assertThat(runs.reserveChat(id, "COMPLETE", null, first)).isZero();
    var row = runs.findById(id).orElseThrow();
    assertThat(row.getChatHistoryJson()).isEqualTo(pair);
    assertThat(row.getRunTitle()).isEqualTo("new title");
    assertThat(row.getChatMessageCount()).isEqualTo(2);
    assertThat(runs.appendChatMessage(id, "user", "next")).isOne();
    row.setChatHistoryJson("[]");
    runs.saveAndFlush(row);
    assertThat(runs.findById(id).orElseThrow().getChatHistoryJson()).contains("next");
  }

  @Test
  void quotaWarningDeduplicatesByUserScopeAndMonth() {
    var repo =
        application.getBean(com.navneet.executespec.notification.NotificationRepository.class);
    String user = UUID.randomUUID().toString();
    assertThat(repo.createQuotaWarning(user, "title", "body", "/billing", "2026-12")).isOne();
    assertThat(repo.createQuotaWarning(user, "title", "body", "/billing", "2026-12")).isZero();
    assertThat(repo.createQuotaWarning(user, "title", "body", "/billing", "2027-01")).isOne();
    assertThat(
            repo.createQuotaWarning(
                UUID.randomUUID().toString(), "title", "body", "/billing", "2026-12"))
        .isOne();
    assertThat(repo.countByUserIdAndReadFalse(user)).isEqualTo(2);
  }

  @Test
  void newAuditHashSurvivesPostgresTimestampRoundTrip() {
    var audit =
        application.getBean(com.navneet.executespec.auth.service.ActivityAuditService.class);
    var repository =
        application.getBean(com.navneet.executespec.auth.repository.ActivityAuditRepository.class);
    var entry =
        com.navneet.executespec.auth.entity.ActivityAudit.builder()
            .eventType("SYNTHETIC_PRECISION_CHECK")
            .entityType("PROJECT")
            .entityId("synthetic")
            .createdAt(java.time.Instant.parse("2026-12-12T01:02:03.123456789Z"))
            .build();
    audit.record(entry);
    var reloaded = repository.findById(entry.getId()).orElseThrow();
    assertThat(reloaded.getCreatedAt())
        .isEqualTo(java.time.Instant.parse("2026-12-12T01:02:03.123456Z"));
    assertThat(reloaded.getRowHash())
        .isEqualTo(
            com.navneet.executespec.auth.service.ActivityAuditService.computeRowHash(
                reloaded.getPrevHash(), reloaded));
    assertThat(audit.verifyChain().clean()).isTrue();
  }

  @Test
  void concurrentHttpBaselineAdmissionHasOneWinnerAndCannotOverwriteLifecycle() throws Exception {
    String runId = "baseline-" + UUID.randomUUID();
    jdbc.update(
        "INSERT INTO pipeline_run(run_id,status,run_mode) VALUES (?,'WORKING','PATCH')", runId);
    var repository =
        application.getBean(com.navneet.executespec.state.repository.PipelineRunRepository.class);
    var mapper = application.getBean(com.fasterxml.jackson.databind.ObjectMapper.class);
    var extractor =
        application.getBean(
            com.navneet.executespec.contractsurface.SpringHttpSurfaceExtractor.class);
    var empty = extractor.extract(java.util.Map.<String, String>of());
    var mapped =
        extractor.extract(
            java.util.Map.of(
                "src/main/java/Fixture.java",
                "@RestController class Fixture { @GetMapping(\"/health\") void health() {} }"));
    var start = new java.util.concurrent.CountDownLatch(1);
    try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      var futures = new java.util.ArrayList<java.util.concurrent.Future<Integer>>();
      for (var snapshot : java.util.List.of(empty, mapped)) {
        String payload =
            mapper.writeValueAsString(
                new com.navneet.executespec.contractsurface.BrownfieldHttpContractGuard
                    .BaselineEnvelope(1, runId, snapshot));
        futures.add(
            executor.submit(
                () -> {
                  start.await();
                  return repository.bindHttpBaselineIfAbsent(runId, snapshot.digest(), payload);
                }));
      }
      start.countDown();
      assertThat(
              futures.get(0).get(10, java.util.concurrent.TimeUnit.SECONDS)
                  + futures.get(1).get(10, java.util.concurrent.TimeUnit.SECONDS))
          .isEqualTo(1);
    }
    var row = repository.findById(runId).orElseThrow();
    var guard =
        application.getBean(
            com.navneet.executespec.contractsurface.BrownfieldHttpContractGuard.class);
    assertThat(guard.captureBaselineIfAbsent(runId, workspace).snapshot().digest())
        .isEqualTo(row.getBrownfieldHttpBaselineDigest());
    jdbc.update("UPDATE pipeline_run SET status='CANCELLED' WHERE run_id=?", runId);
    assertThat(
            repository.updateHttpComparison(
                runId, row.getBrownfieldHttpBaselineDigest(), empty.digest(), "COMPATIBLE", "{}"))
        .isEqualTo(1);
    assertThat(
            repository.updateHttpComparison(
                runId, "f".repeat(64), empty.digest(), "COMPATIBLE", "{}"))
        .isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT status FROM pipeline_run WHERE run_id=?", String.class, runId))
        .isEqualTo("CANCELLED");
  }

  @Test
  void unavailableVerificationFactoriesPersistWithoutAcceptingGeneration() throws Exception {
    com.navneet.executespec.workspacegeneration.UnavailableVerificationReceiptFixture
        .assertPersistence(application, workspace);
  }

  @Test
  void launchTransitionRefusesAbortThatWinsBetweenReadAndSave() {
    String id = launchFixture("EXECUTING");
    var first = new java.util.concurrent.atomic.AtomicBoolean(true);
    boolean won =
        launchTransitions.casUpdateIf(
            id,
            r -> "EXECUTING".equals(r.getStatus()),
            r -> {
              if (first.getAndSet(false)) {
                jdbc.update(
                    "UPDATE execution_run SET status='ABORTED',version=version+1 WHERE id=?", id);
              }
              r.setStatus("COMPLETE");
            });
    assertThat(won).isFalse();
    assertThat(jdbc.queryForObject("SELECT status FROM execution_run WHERE id=?", String.class, id))
        .isEqualTo("ABORTED");
  }

  @Test
  void launchEventsFollowCommitAndAreDiscardedOnRollback() {
    String id = launchFixture("PAUSED");
    var emitted = new java.util.concurrent.atomic.AtomicInteger();
    var tx = new org.springframework.transaction.support.TransactionTemplate(transactions);
    tx.executeWithoutResult(
        status -> {
          assertThat(
                  launchTransitions.casUpdateIf(
                      id, r -> "PAUSED".equals(r.getStatus()), r -> r.setStatus("EXECUTING")))
              .isTrue();
          com.navneet.executespec.execution.service.ExecutionRunCasUpdater.afterCommit(
              emitted::incrementAndGet);
          assertThat(emitted.get()).isZero();
          status.setRollbackOnly();
        });
    assertThat(emitted.get()).isZero();
    assertThat(jdbc.queryForObject("SELECT status FROM execution_run WHERE id=?", String.class, id))
        .isEqualTo("PAUSED");
    tx.executeWithoutResult(
        status -> {
          assertThat(
                  launchTransitions.casUpdateIf(
                      id, r -> "PAUSED".equals(r.getStatus()), r -> r.setStatus("EXECUTING")))
              .isTrue();
          com.navneet.executespec.execution.service.ExecutionRunCasUpdater.afterCommit(
              emitted::incrementAndGet);
          assertThat(emitted.get()).isZero();
        });
    assertThat(emitted.get()).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT status FROM execution_run WHERE id=?", String.class, id))
        .isEqualTo("EXECUTING");
  }

  private String launchFixture(String status) {
    String id = UUID.randomUUID().toString();
    jdbc.update(
        "INSERT INTO org (id,name,domain_patterns,tier,created_by_user_id) VALUES (?,?,?,?,?)",
        id,
        "Synthetic launch fixture",
        "fixture.example.test",
        "ENTERPRISE",
        id);
    jdbc.update(
        "INSERT INTO project (id,org_id,name,created_by,ai_provider) VALUES (?,?,?,?,?)",
        id,
        id,
        "Synthetic launch fixture",
        id,
        "ANTHROPIC");
    jdbc.update(
        "INSERT INTO execution_run (id,project_id,org_id,created_by,status,requirement) VALUES"
            + " (?,?,?,?,?,?)",
        id,
        id,
        id,
        id,
        status,
        "Synthetic transition fixture");
    return id;
  }

  @Autowired com.navneet.executespec.auth.repository.ProjectRepository projects;
  @Autowired com.navneet.executespec.memory.repository.ProjectChatMessageRepository chatMessages;

  @Test
  void compactionPreservesSourcesAndPlacesSummaryBeforeTheRetainedTail() {
    String id = launchFixture("PAUSED");
    var lifecycle = chatLifecycle();
    for (int i = 0; i < 10; i++) lifecycle.begin(chatMessage(id, "message-" + i), null);
    var before = lifecycle.prepareCompaction(id, null);
    var result =
        lifecycle.publishCompaction(
            before, 6, "[Summary of earlier conversation] Decisions preserved", null);
    assertThat(result.compactedFrom()).isEqualTo(4);
    var visible = chatMessages.findByProjectIdOrderByCreatedAtAsc(id);
    assertThat(visible).hasSize(7);
    assertThat(visible.getFirst().getContent()).startsWith("[Summary");
    assertThat(visible.subList(1, 7))
        .extracting(com.navneet.executespec.memory.entity.ProjectChatMessage::getContent)
        .containsExactly(
            "message-4", "message-5", "message-6", "message-7", "message-8", "message-9");
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM project_chat_message WHERE project_id=?", Integer.class, id))
        .isEqualTo(11);
    assertThat(lifecycle.clear(id, null)).isEqualTo(7);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM project_chat_message WHERE project_id=?", Integer.class, id))
        .isZero();
  }

  @Test
  void clearingHistoryFencesBothDelayedReplyAndCompaction() {
    String id = launchFixture("PAUSED");
    var lifecycle = chatLifecycle();
    var turn = lifecycle.begin(chatMessage(id, "user request"), null);
    for (int i = 0; i < 9; i++) lifecycle.begin(chatMessage(id, "message-" + i), null);
    var snapshot = lifecycle.prepareCompaction(id, null);
    lifecycle.clear(id, null);
    var reply = chatMessage(id, "delayed response");
    reply.setRole("ASSISTANT");
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> lifecycle.finish(turn, reply, null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("cleared");
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> lifecycle.publishCompaction(snapshot, 6, "summary", null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("cleared");
    assertThat(chatMessages.findByProjectIdOrderByCreatedAtAsc(id)).isEmpty();
  }

  @Test
  void concurrentHistoryChangeAndRollbackNeverPublishAPartialCompaction() {
    String id = launchFixture("PAUSED");
    var lifecycle = chatLifecycle();
    for (int i = 0; i < 10; i++) lifecycle.begin(chatMessage(id, "message-" + i), null);
    var stale = lifecycle.prepareCompaction(id, null);
    lifecycle.begin(chatMessage(id, "new request"), null);
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> lifecycle.publishCompaction(stale, 6, "stale summary", null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("changed");
    var fresh = lifecycle.prepareCompaction(id, null);
    new org.springframework.transaction.support.TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              lifecycle.publishCompaction(fresh, 6, "rolled back summary", null);
              status.setRollbackOnly();
            });
    assertThat(chatMessages.findByProjectIdOrderByCreatedAtAsc(id)).hasSize(11);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM project_chat_message WHERE project_id=? AND compacted_by IS"
                    + " NOT NULL",
                Integer.class,
                id))
        .isZero();
  }

  private com.navneet.executespec.memory.ProjectChatHistoryLifecycle chatLifecycle() {
    var target =
        new com.navneet.executespec.memory.ProjectChatHistoryLifecycle(
            projects,
            chatMessages,
            jdbc,
            org.mockito.Mockito.mock(
                com.navneet.executespec.project.security.ProjectAccessGuard.class));
    var proxy = new org.springframework.aop.framework.ProxyFactory(target);
    proxy.setProxyTargetClass(true);
    proxy.addAdvice(
        new org.springframework.transaction.interceptor.TransactionInterceptor(
            transactions,
            new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
    return (com.navneet.executespec.memory.ProjectChatHistoryLifecycle) proxy.getProxy();
  }

  private static com.navneet.executespec.memory.entity.ProjectChatMessage chatMessage(
      String id, String content) {
    return com.navneet.executespec.memory.entity.ProjectChatMessage.builder()
        .projectId(id)
        .orgId(id)
        .userId(id)
        .role("USER")
        .content(content)
        .build();
  }

  @Autowired com.navneet.executespec.execution.service.ExecutionLaunchPhaseStore launchPhases;
  @Autowired com.navneet.executespec.execution.service.ExecutionPlanPublisher planPublisher;
  @Autowired com.navneet.executespec.project.repository.ProjectRepoRepository projectRegistry;
  @Autowired com.navneet.executespec.project.repository.ProjectRepoLinkRepository projectLinks;

  @Test
  void phaseIdentityRejectsDuplicateAbortAndSupersededAnalysisResults() {
    String id = launchFixture("SETUP");
    var first =
        launchPhases
            .begin(
                id,
                com.navneet.executespec.execution.service.ExecutionLaunchPhaseStore.Phase.ANALYSING)
            .orElseThrow();
    assertThat(launchPhases.begin(id, first.phase())).isEmpty();
    assertThat(launchPhases.complete(first, row -> row.setStatus("ARCH_REVIEW"))).isTrue();
    var replacement = launchPhases.begin(id, first.phase()).orElseThrow();
    assertThat(launchPhases.complete(first, row -> row.setStatus("ABORTED"))).isFalse();
    jdbc.update("UPDATE execution_run SET status='ABORTED',version=version+1 WHERE id=?", id);
    assertThat(launchPhases.complete(replacement, row -> row.setStatus("ARCH_REVIEW"))).isFalse();
    assertThat(jdbc.queryForObject("SELECT status FROM execution_run WHERE id=?", String.class, id))
        .isEqualTo("ABORTED");
  }

  @Test
  void onlyOneConcurrentPlannerAdmissionWins() throws Exception {
    String id = launchFixture("SETUP");
    var start = new java.util.concurrent.CountDownLatch(1);
    try (var pool = java.util.concurrent.Executors.newFixedThreadPool(4)) {
      var results = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
      for (int i = 0; i < 4; i++)
        results.add(
            pool.submit(
                () -> {
                  start.await();
                  return launchPhases
                      .begin(
                          id,
                          com.navneet.executespec.execution.service.ExecutionLaunchPhaseStore.Phase
                              .PLANNING)
                      .isPresent();
                }));
      start.countDown();
      int won = 0;
      for (var result : results) if (result.get(20, java.util.concurrent.TimeUnit.SECONDS)) won++;
      assertThat(won).isEqualTo(1);
    }
  }

  @Test
  void completePlanGraphRollsBackTogetherAndSuccessfulPublicationIsOneShot() {
    String id = launchFixture("SETUP");
    var repo =
        projectRegistry.saveAndFlush(
            com.navneet.executespec.project.entity.ProjectRepo.builder()
                .scope(com.navneet.executespec.project.entity.ProjectRepo.Scope.ORG)
                .ownerOrgId(id)
                .githubRepoFullName("synthetic/" + id)
                .githubOwner("synthetic")
                .scmRepositoryId("synthetic-" + id)
                .scmCloneUrl("https://github.com/synthetic/" + id + ".git")
                .sourceKey("synthetic/" + id)
                .build());
    projectLinks.saveAndFlush(
        com.navneet.executespec.project.entity.ProjectRepoLink.builder()
            .projectId(id)
            .repoId(repo.getId())
            .linkedBy(id)
            .build());
    var claim =
        launchPhases
            .begin(
                id,
                com.navneet.executespec.execution.service.ExecutionLaunchPhaseStore.Phase.PLANNING)
            .orElseThrow();
    var first =
        new com.navneet.executespec.execution.model.SolutionSpec(
            1,
            "First",
            "synthetic",
            repo.getId().toString(),
            "",
            java.util.List.of(),
            java.util.List.of(),
            10L,
            "LOW");
    var invalid =
        new com.navneet.executespec.execution.model.SolutionSpec(
            2,
            null,
            "synthetic",
            repo.getId().toString(),
            "",
            java.util.List.of(),
            java.util.List.of(),
            10L,
            "LOW");
    var bad =
        new com.navneet.executespec.execution.model.ExecutionPlan(
            java.util.List.of(first, invalid),
            java.util.List.of(),
            java.util.List.of(),
            20L,
            java.math.BigDecimal.ZERO);
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> launchPhases.complete(claim, row -> planPublisher.publish(row, bad)))
        .isInstanceOf(RuntimeException.class);
    assertThat(
            jdbc.queryForObject(
                "SELECT execution_plan FROM execution_run WHERE id=?", String.class, id))
        .isNull();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM execution_solution WHERE execution_run_id=?",
                Integer.class,
                id))
        .isZero();
    assertThat(launchPhases.isCurrent(claim)).isTrue();
    var second =
        new com.navneet.executespec.execution.model.SolutionSpec(
            2,
            "Second",
            "synthetic",
            repo.getId().toString(),
            "",
            java.util.List.of(),
            java.util.List.of(),
            10L,
            "LOW");
    var good =
        new com.navneet.executespec.execution.model.ExecutionPlan(
            java.util.List.of(first, second),
            java.util.List.of(new com.navneet.executespec.execution.model.DependencyEdge(1, 2)),
            java.util.List.of(),
            20L,
            java.math.BigDecimal.ZERO);
    assertThat(launchPhases.complete(claim, row -> planPublisher.publish(row, good))).isTrue();
    assertThat(launchPhases.complete(claim, row -> planPublisher.publish(row, good))).isFalse();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM execution_solution WHERE execution_run_id=?",
                Integer.class,
                id))
        .isEqualTo(2);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM execution_solution_repo r JOIN execution_solution s ON"
                    + " s.id=r.solution_id WHERE s.execution_run_id=?",
                Integer.class,
                id))
        .isEqualTo(2);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM execution_solution_dependency d JOIN execution_solution s ON"
                    + " s.id=d.solution_id WHERE s.execution_run_id=?",
                Integer.class,
                id))
        .isEqualTo(1);
  }

  @DynamicPropertySource
  static void configure(DynamicPropertyRegistry registry) throws Exception {
    String url = System.getProperty("repair.postgres.url");
    String user = System.getProperty("repair.postgres.user", "repair");
    String password = System.getProperty("repair.postgres.password", "synthetic");
    String redisHost = System.getProperty("repair.redis.host");
    String redisPort = System.getProperty("repair.redis.port");
    if (redisHost == null || redisPort == null)
      throw new IllegalArgumentException("Explicit disposable Redis host/port required");
    admin = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
    database = "repair_boot_" + UUID.randomUUID().toString().replace("-", "");
    admin.execute("CREATE DATABASE " + database);
    String base = url.split("\\?", 2)[0];
    String isolatedUrl = base.substring(0, base.lastIndexOf('/') + 1) + database;
    workspace = Files.createTempDirectory("repair-boot-workspace-");
    registry.add("spring.datasource.url", () -> isolatedUrl);
    registry.add("spring.datasource.username", () -> user);
    registry.add("spring.datasource.password", () -> password);
    registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    registry.add("spring.data.redis.host", () -> redisHost);
    registry.add("spring.data.redis.port", () -> redisPort);
    registry.add("spring.ai.anthropic.api-key", () -> "synthetic-unused");
    registry.add("spring.ai.openai.api-key", () -> "synthetic-unused");
    registry.add("durability.task-checkpoint.enabled", () -> "false");
    registry.add("agent.workspace", () -> workspace.toString());
    registry.add("server.address", () -> "127.0.0.1");
  }

  @Test
  void fullServletAndPersistenceContextBootsAgainstMigratedSchema() {
    assertThat(application.isActive()).isTrue();
    assertThat(entityManagerFactory.isOpen()).isTrue();
    assertThat(
            jdbc.queryForObject(
                "SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank"
                    + " DESC LIMIT 1",
                String.class))
        .isEqualTo("422");
  }

  static void cleanup() throws Exception {
    if (admin != null && database != null)
      admin.execute("DROP DATABASE " + database + " WITH (FORCE)");
    if (workspace != null) {
      try (var paths = Files.walk(workspace)) {
        for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList())
          Files.deleteIfExists(path);
      }
    }
  }

  public static class Cleanup extends AbstractTestExecutionListener {
    @Override
    public int getOrder() {
      return 1000;
    }

    @Override
    public void afterTestClass(TestContext context) throws Exception {
      // Spring closes the dirty context before this lower-order cleanup listener runs.
      cleanup();
    }
  }
}
