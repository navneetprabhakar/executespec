package com.navneet.executespec.codereview;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import java.util.*;

import com.navneet.executespec.auth.entity.*;
import com.navneet.executespec.auth.repository.ProjectRepository;
import com.navneet.executespec.auth.security.AppUserDetails;
import com.navneet.executespec.codereview.entity.CodeReviewScan;
import com.navneet.executespec.project.security.ProjectAccessGuard;
import com.navneet.executespec.project.service.ProjectRepoService;
import com.navneet.executespec.security.GeneratedSecretScanner;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class CodeReviewReportVisibilityTest {
  @ParameterizedTest
  @CsvSource({
    "ORG_ADMIN,host,true",
    "BILLING_ADMIN,host,true",
    "PROJECT_DEVELOPER,host,false",
    "ORG_ADMIN,other,false"
  })
  void detailLatestAndDownloadApplySameOwningOrgCostPolicy(
      String role, String org, boolean visible) {
    var service = mock(CodeReviewService.class);
    var guard = mock(ProjectAccessGuard.class);
    var projects = mock(ProjectRepository.class);
    var controller =
        new CodeReviewController(
            service,
            guard,
            mock(ProjectRepoService.class),
            mock(CodeReviewAutofixService.class),
            new GeneratedSecretScanner(),
            projects);
    var principal =
        new AppUserDetails(
            AppUser.builder().id("synthetic-user").orgId(org).globalRole("USER").build(),
            OrgMember.builder().orgId(org).orgRole(role).build());
    String markdown =
        "# Review\n"
            + "An unrelated example costs $99.00.\n\n"
            + "_Cost: $12.34 · 100 input · 20 output tokens_\n";
    var row =
        CodeReviewScan.builder()
            .id(UUID.randomUUID())
            .projectId("project")
            .repoFullName("synthetic/repo")
            .scannedSha("a".repeat(40))
            .costUsd(12.34)
            .reportMarkdown(markdown)
            .build();
    when(projects.findById("project"))
        .thenReturn(Optional.of(Project.builder().id("project").orgId("host").build()));
    when(service.findScan(row.getId())).thenReturn(row);
    when(service.latestForProjectRepoAnyStatus("project", "synthetic/repo"))
        .thenReturn(Optional.of(row));
    when(service.issuesFor(row.getId())).thenReturn(List.of());
    var detail = controller.get(row.getId(), principal).getBody();
    var latest = controller.latest("project", "synthetic/repo", principal).getBody();
    String download = controller.downloadReport(row.getId(), principal).getBody();
    String expected = visible ? markdown : markdown.replace("_Cost: $12.34", "_Cost withheld");
    assertThat(detail.reportMarkdown()).isEqualTo(expected);
    assertThat(latest.reportMarkdown()).isEqualTo(expected);
    assertThat(download).isEqualTo(expected);
    assertThat(detail.scan().costUsd()).isEqualTo(visible ? 12.34 : null);
    verify(guard, times(3)).assertCanRead("project", principal);
  }

  @Test
  void missingAndUnavailableReportsStayUnchanged() {
    assertThat(CodeReviewReportVisibility.forViewer(null, false)).isNull();
    String unknown = "_Cost unavailable · unknown input · unknown output tokens_\n";
    assertThat(CodeReviewReportVisibility.forViewer(unknown, false)).isEqualTo(unknown);
  }
}
