package com.navneet.executespec.sse;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;

import com.navneet.executespec.auth.entity.AppUser;
import com.navneet.executespec.auth.security.*;
import com.navneet.executespec.auth.service.PersonalAccessTokenService;
import com.navneet.executespec.config.featureflag.FeatureFlagService;
import com.navneet.executespec.support.TestObjectProviders;

import org.junit.jupiter.api.Test;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.web.server.ResponseStatusException;

class SseSubscriptionAccessTest {
  private final FeatureFlagService flags = mock(FeatureFlagService.class);
  private final JwtUtil jwt =
      new JwtUtil(
          "synthetic-sse-access-tests-secret-0123456789", 15, 7, TestObjectProviders.of(flags));
  private final UserDetailsServiceImpl users = mock(UserDetailsServiceImpl.class);
  private final PersonalAccessTokenService pats = mock(PersonalAccessTokenService.class);
  private final SseSubscriptionAccess access = new SseSubscriptionAccess(jwt, users, pats);
  private final AppUserDetails user =
      new AppUserDetails(
          AppUser.builder().id("user-1").status("ACTIVE").globalRole("USER").build(), null);

  private Runnable scoped(String resource) {
    when(users.loadUserById("user-1")).thenReturn(user);
    return access.authorize(
        jwt.generateSseToken("user-1", resource),
        null,
        resource,
        "/api/runs/run-1/events",
        null,
        current -> assertThat(current).isSameAs(user));
  }

  @Test
  void globalRevocationClosesPreviouslyAdmittedStream() {
    Runnable check = scoped("run-1");
    when(flags.getString("force_logout_epoch", null))
        .thenReturn(Instant.now().plusSeconds(1).toString());
    assertThatThrownBy(check::run)
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("401");
  }

  @Test
  void perUserRevocationClosesPreviouslyAdmittedStream() {
    Runnable check = scoped("run-1");
    user.getUser().setTokenInvalidatedAt(Instant.now().plusSeconds(1));
    assertThatThrownBy(check::run)
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("401");
  }

  @Test
  void deletedAndSuspendedUsersCannotContinue() {
    Runnable check = scoped("run-1");
    user.getUser().setStatus("SUSPENDED");
    assertThatThrownBy(check::run).isInstanceOf(ResponseStatusException.class);
    when(users.loadUserById("user-1")).thenThrow(new UsernameNotFoundException("missing"));
    assertThatThrownBy(check::run)
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("401");
  }

  @Test
  void currentResourceAuthorityIsReevaluated() {
    when(users.loadUserById("user-1")).thenReturn(user);
    AtomicBoolean allowed = new AtomicBoolean(true);
    Runnable check =
        access.authorize(
            jwt.generateSseToken("user-1", "run-1"),
            null,
            "run-1",
            "/api/runs/run-1/events",
            null,
            current -> {
              if (!allowed.get())
                throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.FORBIDDEN);
            });
    allowed.set(false);
    assertThatThrownBy(check::run).hasMessageContaining("403");
    verify(users, times(2)).loadUserById("user-1");
  }

  @Test
  void resourceAndPurposeRemainExact() {
    for (String wrong :
        java.util.List.of(
            jwt.generateSseToken("user-1", "other-run"),
            jwt.generateSseToken("user-1", "exec:run-1"),
            jwt.generateRefreshToken(user.getUser()),
            jwt.generateAccessToken(user.getUser(), null))) {
      assertThatThrownBy(
              () ->
                  access.authorize(
                      wrong,
                      null,
                      "run-1",
                      "/api/runs/run-1/events",
                      null,
                      current -> fail("must not authorize resource")))
          .hasMessageContaining("401");
    }
    verifyNoInteractions(users);
  }

  @Test
  void bearerFallbackRetainsCurrentUserRevocation() {
    when(users.loadUserById("user-1")).thenReturn(user);
    Runnable check =
        access.authorize(
            "invalid-scoped-token",
            "Bearer " + jwt.generateAccessToken(user.getUser(), null),
            "run-1",
            "/api/runs/run-1/events",
            user,
            current -> {});
    user.getUser().setTokenInvalidatedAt(Instant.now().plusSeconds(1));
    assertThatThrownBy(check::run).hasMessageContaining("401");
  }

  @Test
  void patFallbackRetainsScopesAndRevocation() {
    when(users.loadUserById("user-1")).thenReturn(user);
    when(pats.resolveToken("es_pat_synthetic"))
        .thenReturn(new PersonalAccessTokenService.ResolvedToken("pat-1", "user-1", "api:read"));
    Runnable check =
        access.authorize(
            null,
            "Bearer es_pat_synthetic",
            "run-1",
            "/api/runs/run-1/events",
            user,
            current -> {});
    when(pats.resolveToken("es_pat_synthetic"))
        .thenReturn(new PersonalAccessTokenService.ResolvedToken("pat-1", "user-1", "agent:write"));
    assertThatThrownBy(check::run).hasMessageContaining("403");
    when(pats.resolveToken("es_pat_synthetic")).thenReturn(null);
    assertThatThrownBy(check::run).hasMessageContaining("401");
  }
}
