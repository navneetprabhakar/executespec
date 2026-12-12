package com.navneet.executespec.benchmark;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.navneet.executespec.auth.entity.AppUser;
import com.navneet.executespec.auth.security.AppUserDetails;
import com.navneet.executespec.auth.security.JwtUtil;
import com.navneet.executespec.auth.security.UserDetailsServiceImpl;
import com.navneet.executespec.auth.service.PersonalAccessTokenService;
import com.navneet.executespec.config.featureflag.FeatureFlagService;
import com.navneet.executespec.sse.SseSubscriptionAccess;
import com.navneet.executespec.support.TestObjectProviders;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class BenchmarkSseAuthorityTest {
  @Test
  void liveBenchmarkFeedRechecksCurrentAdministratorRole() {
    var jwt =
        new JwtUtil(
            "synthetic-benchmark-sse-secret-0123456789",
            15,
            7,
            TestObjectProviders.of(mock(FeatureFlagService.class)));
    var users = mock(UserDetailsServiceImpl.class);
    var user =
        new AppUserDetails(
            AppUser.builder().id("admin-1").status("ACTIVE").globalRole("SUPER_ADMIN").build(),
            null);
    when(users.loadUserById("admin-1")).thenReturn(user);
    var access = new SseSubscriptionAccess(jwt, users, mock(PersonalAccessTokenService.class));
    var service = mock(BenchmarkTrackingService.class);
    var controller = new BenchmarkTrackingController(service, access);
    controller.stream(
        user, "benchmark-1", "17", "Bearer " + jwt.generateAccessToken(user.getUser(), null));
    var captured = ArgumentCaptor.forClass(Runnable.class);
    verify(service).subscribe(eq("benchmark-1"), eq("17"), captured.capture());
    user.getUser().setGlobalRole("USER");
    assertThatThrownBy(captured.getValue()::run).hasMessageContaining("403");
  }
}
