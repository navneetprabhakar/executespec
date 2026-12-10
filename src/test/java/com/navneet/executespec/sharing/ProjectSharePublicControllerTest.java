package com.navneet.executespec.sharing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.navneet.executespec.auth.entity.Project;
import com.navneet.executespec.auth.repository.ProjectRepository;
import com.navneet.executespec.codeintel.repository.ProjectArchitectureDocRepository;
import com.navneet.executespec.codereview.repository.CodeReviewIssueRepository;
import com.navneet.executespec.codereview.repository.CodeReviewScanRepository;
import com.navneet.executespec.prreview.repository.PrReviewCommentRepository;
import com.navneet.executespec.prreview.repository.PrReviewRepository;
import com.navneet.executespec.report.ValidationReportRepository;
import com.navneet.executespec.report.ValidationReportService;
import com.navneet.executespec.report.entity.PipelineResult;
import com.navneet.executespec.report.entity.ValidationReport;
import com.navneet.executespec.router.LlmProvider;
import com.navneet.executespec.security.GeneratedSecretScanner;
import com.navneet.executespec.sharing.controller.ProjectSharePublicController;
import com.navneet.executespec.sharing.entity.ProjectShareLink;
import com.navneet.executespec.sharing.service.ProjectShareLinkService;
import com.navneet.executespec.state.entity.PipelineRun;
import com.navneet.executespec.state.repository.PipelineRunRepository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.web.server.ResponseStatusException;

class ProjectSharePublicControllerTest {

  private ProjectShareLinkService linkService;
  private ProjectRepository projectRepo;
  private ValidationReportRepository reportRepo;
  private PipelineRunRepository runRepo;
  private ProjectSharePublicController controller;
  private HttpServletRequest request;
  private CodeReviewScanRepository scanRepo;

  @BeforeEach
  void setUp() {
    linkService = mock(ProjectShareLinkService.class);
    projectRepo = mock(ProjectRepository.class);
    reportRepo = mock(ValidationReportRepository.class);
    runRepo = mock(PipelineRunRepository.class);
    request = mock(HttpServletRequest.class);
    scanRepo = mock(CodeReviewScanRepository.class);
    ValidationReportService reportService =
        new ValidationReportService(
            reportRepo,
            null,
            new ObjectMapper(),
            null,
            null,
            null,
            null,
            mock(ApplicationEventPublisher.class),
            null);
    controller =
        new ProjectSharePublicController(
            linkService,
            runRepo,
            reportRepo,
            reportService,
            scanRepo,
            mock(CodeReviewIssueRepository.class),
            mock(PrReviewRepository.class),
            mock(PrReviewCommentRepository.class),
            mock(ProjectArchitectureDocRepository.class),
            projectRepo,
            new GeneratedSecretScanner(),
            new ObjectMapper().findAndRegisterModules());
  }

  @Test
  void publicReviewShareCannotGrantBillingVisibility() {
    UUID id = UUID.randomUUID();
    var link =
        ProjectShareLink.builder()
            .id(UUID.randomUUID())
            .projectId("p-1")
            .surface(ProjectShareLink.Surface.CODE_REVIEW)
            .scopeId(id.toString())
            .build();
    when(linkService.resolveActive(eq("synthetic-token"), any())).thenReturn(link);
    when(scanRepo.findById(id))
        .thenReturn(
            Optional.of(
                com.navneet.executespec.codereview.entity.CodeReviewScan.builder()
                    .id(id)
                    .projectId("p-1")
                    .reportMarkdown("# Review\n_Cost: $12.34 · 100 input · 20 output tokens_\n")
                    .build()));
    var body = controller.sharedCodeReview("synthetic-token", request).getBody();
    assertNotNull(body);
    org.assertj.core.api.Assertions.assertThat(body.reportMarkdown())
        .contains("Cost withheld", "100 input")
        .doesNotContain("12.34");
    verify(linkService).recordView(eq(link), any());
  }

  @Test
  void publicPayloadWithCredentialLikeMaterialIsRejectedWithoutReturningTheCredential() {
    String secret = "github_pat_" + "A1".repeat(25);
    ProjectShareLink link =
        ProjectShareLink.builder()
            .id(UUID.randomUUID())
            .projectId("p-1")
            .token("tok-secret")
            .surface(ProjectShareLink.Surface.PROJECT_OVERVIEW)
            .label("leaked " + secret)
            .createdByUserId("u-1")
            .createdAt(Instant.now())
            .build();
    when(linkService.resolveActive(eq("tok-secret"), any())).thenReturn(link);

    ResponseStatusException error =
        assertThrows(ResponseStatusException.class, () -> controller.meta("tok-secret", request));

    assertEquals(422, error.getStatusCode().value());
    assertFalse(error.getReason().contains(secret));
  }

  @Test
  void shared_validation_report_includes_score_and_evidence_ledger() {
    ProjectShareLink link =
        ProjectShareLink.builder()
            .id(UUID.randomUUID())
            .projectId("p-1")
            .token("tok-report")
            .surface(ProjectShareLink.Surface.VALIDATION_REPORT)
            .scopeId("run-1")
            .createdByUserId("u-1")
            .createdAt(Instant.now())
            .build();
    when(linkService.resolveActive(eq("tok-report"), any())).thenReturn(link);
    when(runRepo.findById("run-1"))
        .thenReturn(Optional.of(PipelineRun.builder().runId("run-1").projectId("p-1").build()));
    when(reportRepo.findByRunId("run-1"))
        .thenReturn(
            Optional.of(
                ValidationReport.builder()
                    .id("vr-1")
                    .runId("run-1")
                    .pipelineResult(PipelineResult.PASSED)
                    .issuesJson("[]")
                    .filesGenerated(1)
                    .finalBuildPassed(true)
                    .testsPassed(1)
                    .testsTotal(1)
                    .reviewerVerdict("CLEAN")
                    .verifiedScore(100)
                    .rubricScore(100)
                    .build()));

    var body = controller.sharedReport("tok-report", request).getBody();

    assertNotNull(body);
    assertEquals(100, body.verifiedScore());
    assertEquals(100, body.rubricScore());
    assertNotNull(body.verificationLedger());
    // RR-1646: the shared ledger still carries a provenance label for the tests row, but the
    // persisted counts come from runner report files read off disk with no exit-code check, so a
    // public report must not present them as DETERMINISTIC (independent-of-LLM) proof.
    assertEquals(
        "UNVERIFIED_COUNT",
        body.verificationLedger().stream()
            .filter(entry -> "tests".equals(entry.id()))
            .findFirst()
            .orElseThrow()
            .source());
  }

  @Test
  void shared_validation_report_rejects_stale_evidence() {
    ProjectShareLink link =
        ProjectShareLink.builder()
            .id(UUID.randomUUID())
            .projectId("p-1")
            .token("tok-stale-report")
            .surface(ProjectShareLink.Surface.VALIDATION_REPORT)
            .scopeId("run-stale")
            .createdByUserId("u-1")
            .createdAt(Instant.now())
            .build();
    when(linkService.resolveActive(eq("tok-stale-report"), any())).thenReturn(link);
    when(reportRepo.findByRunId("run-stale"))
        .thenReturn(
            Optional.of(
                ValidationReport.builder()
                    .id("vr-stale")
                    .runId("run-stale")
                    .status("STALE")
                    .pipelineResult(PipelineResult.PASSED)
                    .verifiedScore(100)
                    .build()));

    ResponseStatusException error =
        assertThrows(
            ResponseStatusException.class,
            () -> controller.sharedReport("tok-stale-report", request));

    assertEquals(404, error.getStatusCode().value());
  }

  @Test
  void shared_project_returns_public_project_snapshot_and_records_view() {
    Instant created = Instant.parse("2026-06-01T10:15:30Z");
    Instant updated = Instant.parse("2026-06-02T10:15:30Z");
    ProjectShareLink link = projectOverviewLink("tok-project", "p-1");
    link.setLabel("Migration snapshot");
    when(linkService.resolveActive(eq("tok-project"), any())).thenReturn(link);
    when(projectRepo.findById("p-1"))
        .thenReturn(
            Optional.of(
                Project.builder()
                    .id("p-1")
                    .orgId("org-1")
                    .name("Payments Platform")
                    .description("API migration")
                    .status("ACTIVE")
                    .aiProvider(LlmProvider.DEEPSEEK)
                    .githubOwner("executespec")
                    .createdBy("u-1")
                    .createdAt(created)
                    .updatedAt(updated)
                    .build()));

    ProjectSharePublicController.SharedProjectOverview body =
        controller.sharedProject("tok-project", request).getBody();

    assertNotNull(body);
    assertEquals("Payments Platform", body.name());
    assertEquals("API migration", body.description());
    assertEquals("ACTIVE", body.status());
    assertEquals(created, body.createdAt());
    assertEquals(updated, body.updatedAt());
    assertEquals("Migration snapshot", body.label());
    verify(linkService).recordView(eq(link), any());
  }

  @Test
  void shared_project_dto_does_not_serialize_internal_tenant_or_routing_fields() throws Exception {
    ProjectShareLink link = projectOverviewLink("tok-project", "p-1");
    when(linkService.resolveActive(eq("tok-project"), any())).thenReturn(link);
    when(projectRepo.findById("p-1"))
        .thenReturn(
            Optional.of(
                Project.builder()
                    .id("p-1")
                    .orgId("org-secret")
                    .name("Payments Platform")
                    .aiProvider(LlmProvider.DEEPSEEK)
                    .githubOwner("private-owner")
                    .createdBy("user-secret")
                    .build()));

    String json =
        new ObjectMapper()
            .findAndRegisterModules()
            .writeValueAsString(controller.sharedProject("tok-project", request).getBody());

    assertFalse(json.contains("p-1"));
    assertFalse(json.contains("org-secret"));
    assertFalse(json.contains("DEEPSEEK"));
    assertFalse(json.contains("private-owner"));
    assertFalse(json.contains("user-secret"));
  }

  @Test
  void metadata_does_not_disclose_scope_or_project_identifiers() throws Exception {
    ProjectShareLink link = projectOverviewLink("tok-project", "p-1");
    link.setScopeId("internal-scope");
    when(linkService.resolveActive(eq("tok-project"), any())).thenReturn(link);

    String json =
        new ObjectMapper()
            .findAndRegisterModules()
            .writeValueAsString(controller.meta("tok-project", request).getBody());

    assertFalse(json.contains("p-1"));
    assertFalse(json.contains("internal-scope"));
  }

  @Test
  void shared_project_rejects_token_for_other_surface() {
    ProjectShareLink link =
        ProjectShareLink.builder()
            .id(UUID.randomUUID())
            .projectId("p-1")
            .token("tok-run")
            .surface(ProjectShareLink.Surface.RUN_DETAIL)
            .scopeId("run-1")
            .createdByUserId("u-1")
            .createdAt(Instant.now())
            .build();
    when(linkService.resolveActive(eq("tok-run"), any())).thenReturn(link);

    ResponseStatusException ex =
        assertThrows(
            ResponseStatusException.class, () -> controller.sharedProject("tok-run", request));

    assertEquals(404, ex.getStatusCode().value());
  }

  private static ProjectShareLink projectOverviewLink(String token, String projectId) {
    return ProjectShareLink.builder()
        .id(UUID.randomUUID())
        .projectId(projectId)
        .token(token)
        .surface(ProjectShareLink.Surface.PROJECT_OVERVIEW)
        .createdByUserId("u-1")
        .createdAt(Instant.now())
        .build();
  }
}
