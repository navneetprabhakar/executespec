package com.navneet.executespec.auth.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.navneet.executespec.auth.entity.AppUser;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

/**
 * RR-1191 — GLOBAL analytics scope requires explicit SUPER_ADMIN authority; a tenant caller must
 * have a non-null org, and a null-org ordinary account is refused rather than silently widened to
 * cross-tenant data.
 */
class RunAccessGuardAnalyticsScopeTest {

  private final RunAccessGuard guard =
      new RunAccessGuard(mock(com.navneet.executespec.state.StateStore.class), null);

  private static AppUserDetails principal(String globalRole, String orgId) {
    AppUser user =
        AppUser.builder()
            .id("user-1")
            .email("u@example.com")
            .orgId(orgId)
            .globalRole(globalRole)
            .status("ACTIVE")
            .build();
    return new AppUserDetails(
        user,
        orgId == null
            ? null
            : com.navneet.executespec.auth.entity.OrgMember.builder()
                .orgId(orgId)
                .userId("user-1")
                .orgRole("DEVELOPER")
                .build());
  }

  @Test
  void superAdminResolvesToGlobalScope() {
    var scope = guard.resolveAnalyticsScope(principal("SUPER_ADMIN", null));
    assertThat(scope.global()).isTrue();
    assertThat(scope.orgId()).isNull();
  }

  @Test
  void ordinaryUserResolvesToTheirOrg() {
    var scope = guard.resolveAnalyticsScope(principal("USER", "org-a"));
    assertThat(scope.global()).isFalse();
    assertThat(scope.orgId()).isEqualTo("org-a");
  }

  @Test
  void nullOrgOrdinaryUserIsRefusedNotWidenedToGlobal() {
    assertThatThrownBy(() -> guard.resolveAnalyticsScope(principal("USER", null)))
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("403");
  }

  @Test
  void blankOrgOrdinaryUserIsRefused() {
    assertThatThrownBy(() -> guard.resolveAnalyticsScope(principal("USER", "  ")))
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("403");
  }

  @Test
  void rejectsMissingUnknownOrMismatchedMembership() {
    AppUserDetails valid = principal("USER", "org-a");
    for (var member :
        java.util.Arrays.asList(
            null,
            com.navneet.executespec.auth.entity.OrgMember.builder()
                .orgId("org-a")
                .userId("user-1")
                .orgRole("GUEST")
                .build(),
            com.navneet.executespec.auth.entity.OrgMember.builder()
                .orgId("org-b")
                .userId("user-1")
                .orgRole("DEVELOPER")
                .build(),
            com.navneet.executespec.auth.entity.OrgMember.builder()
                .orgId("org-a")
                .userId("other-user")
                .orgRole("ORG_ADMIN")
                .build())) {
      assertThatThrownBy(
              () -> guard.resolveAnalyticsScope(new AppUserDetails(valid.getUser(), member)))
          .isInstanceOf(ResponseStatusException.class)
          .hasMessageContaining("403");
    }
  }

  @Test
  void recognizedRolesRetainTenantScope() {
    for (String role : java.util.List.of("DEVELOPER", "ORG_ADMIN", "BILLING_ADMIN")) {
      AppUserDetails user = principal("USER", "org-a");
      user.getOrgMember().setOrgRole(role);
      assertThat(guard.resolveAnalyticsScope(user))
          .isEqualTo(new RunAccessGuard.AnalyticsScope(false, "org-a"));
    }
  }

  @Test
  void bothAnalyticsCallersDenyBeforeQueryingData() {
    var store = mock(com.navneet.executespec.state.StateStore.class);
    var realGuard = new RunAccessGuard(store, null);
    var valid = principal("USER", "org-a");
    var orphan = new AppUserDetails(valid.getUser(), null);
    var timeline = new com.navneet.executespec.api.controller.TimelineController(store, realGuard);
    var summary = new com.navneet.executespec.api.controller.UserRunsController(store, realGuard);
    assertThatThrownBy(() -> timeline.modelComparison(30, orphan))
        .isInstanceOf(ResponseStatusException.class);
    assertThatThrownBy(() -> summary.userRunsSummary(30, orphan))
        .isInstanceOf(ResponseStatusException.class);
    org.mockito.Mockito.verifyNoInteractions(store);
  }

  @Test
  void bothAnalyticsCallersKeepTenantAndSuperAdminQueriesDistinct() {
    var store = mock(com.navneet.executespec.state.StateStore.class);
    var realGuard = new RunAccessGuard(store, null);
    var timeline = new com.navneet.executespec.api.controller.TimelineController(store, realGuard);
    var summary = new com.navneet.executespec.api.controller.UserRunsController(store, realGuard);
    timeline.modelComparison(30, principal("USER", "org-a"));
    summary.userRunsSummary(30, principal("USER", "org-a"));
    timeline.modelComparison(30, principal("SUPER_ADMIN", null));
    summary.userRunsSummary(30, principal("SUPER_ADMIN", null));
    org.mockito.Mockito.verify(store).computeModelComparisonForOrg(30, "org-a");
    org.mockito.Mockito.verify(store).computeUserRunsSummary("org-a", 30);
    org.mockito.Mockito.verify(store).computeModelComparison(30);
    org.mockito.Mockito.verify(store).computeUserRunsSummaryGlobal(30);
    org.mockito.Mockito.verifyNoMoreInteractions(store);
  }
}
