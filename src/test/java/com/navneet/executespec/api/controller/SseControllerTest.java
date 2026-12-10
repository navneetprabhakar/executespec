package com.navneet.executespec.api.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.navneet.executespec.auth.security.JwtUtil;
import com.navneet.executespec.auth.security.RunAccessGuard;
import com.navneet.executespec.sse.SseBroadcaster;

import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

class SseControllerTest {

  private final SseBroadcaster broadcaster = mock(SseBroadcaster.class);
  private final RunAccessGuard guard = mock(RunAccessGuard.class);
  private final JwtUtil jwtUtil = mock(JwtUtil.class);
  private final com.navneet.executespec.auth.security.UserDetailsServiceImpl users =
      mock(com.navneet.executespec.auth.security.UserDetailsServiceImpl.class);
  private final com.navneet.executespec.auth.security.AppUserDetails user =
      new com.navneet.executespec.auth.security.AppUserDetails(
          com.navneet.executespec.auth.entity.AppUser.builder()
              .id("user-1")
              .status("ACTIVE")
              .build(),
          null);
  private final com.navneet.executespec.sse.SseSubscriptionAccess access =
      new com.navneet.executespec.sse.SseSubscriptionAccess(
          jwtUtil,
          users,
          mock(com.navneet.executespec.auth.service.PersonalAccessTokenService.class));
  private final SseController controller = new SseController(broadcaster, guard, jwtUtil, access);

  @org.junit.jupiter.api.BeforeEach
  void setup() {
    when(users.loadUserById("user-1")).thenReturn(user);
    when(jwtUtil.validateSseToken("token-1", "run-1", null)).thenReturn("user-1");
  }

  @Test
  void queryLastEventIdIsUsedWhenHeaderIsUnavailable() {
    var emitter = new SseEmitter();
    when(jwtUtil.validateSseToken("token-1", "run-1")).thenReturn("user-1");
    when(broadcaster.subscribe(eq("run-1"), eq("17"), any(Runnable.class))).thenReturn(emitter);

    var actual = controller.subscribe("run-1", "token-1", "17", null, null, null);

    assertThat(actual).isSameAs(emitter);
    verify(broadcaster).subscribe(eq("run-1"), eq("17"), any(Runnable.class));
  }

  @Test
  void headerLastEventIdWinsOverQueryFallback() {
    var emitter = new SseEmitter();
    when(jwtUtil.validateSseToken("token-1", "run-1")).thenReturn("user-1");
    when(broadcaster.subscribe(eq("run-1"), eq("19"), any(Runnable.class))).thenReturn(emitter);

    controller.subscribe("run-1", "token-1", "17", "19", null, null);

    verify(broadcaster).subscribe(eq("run-1"), eq("19"), any(Runnable.class));
  }

  @Test
  void scopedSubscriptionChecksCurrentRunAccessBeforeRegistering() {
    when(jwtUtil.validateSseToken("token-1", "run-1")).thenReturn("user-1");
    doThrow(
            new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.FORBIDDEN))
        .when(guard)
        .requireRunAccess("run-1", user);
    assertThatThrownBy(() -> controller.subscribe("run-1", "token-1", null, null, null, null))
        .hasMessageContaining("403");
    org.mockito.Mockito.verifyNoInteractions(broadcaster);
  }
}
