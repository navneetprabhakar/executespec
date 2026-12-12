package com.navneet.executespec.sse;

import java.util.function.Consumer;
import java.util.function.Supplier;

import com.navneet.executespec.auth.security.AppUserDetails;
import com.navneet.executespec.auth.security.JwtUtil;
import com.navneet.executespec.auth.security.PatScopePolicy;
import com.navneet.executespec.auth.security.UserDetailsServiceImpl;
import com.navneet.executespec.auth.service.PersonalAccessTokenService;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import lombok.RequiredArgsConstructor;

/** Creates credential-bound checks shared by admission, replay, live delivery and heartbeats. */
@Component
@RequiredArgsConstructor
public class SseSubscriptionAccess {
  private final JwtUtil jwt;
  private final UserDetailsServiceImpl users;
  private final PersonalAccessTokenService personalTokens;

  public Runnable authorize(
      String scopedToken,
      String authorization,
      String resource,
      String requestPath,
      AppUserDetails authenticated,
      Consumer<AppUserDetails> resourceAccess) {
    Supplier<AppUserDetails> identity;
    String scopedUser =
        scopedToken == null || scopedToken.isBlank()
            ? null
            : jwt.validateSseToken(scopedToken, resource);
    if (scopedUser != null) {
      identity =
          () -> {
            AppUserDetails current = active(scopedUser);
            if (!scopedUser.equals(
                jwt.validateSseToken(
                    scopedToken, resource, current.getUser().getTokenInvalidatedAt())))
              throw unauthorized();
            return current;
          };
    } else {
      if (authenticated == null || authorization == null || !authorization.startsWith("Bearer "))
        throw unauthorized();
      String credential = authorization.substring(7);
      String userId = authenticated.getUser().getId();
      identity =
          () -> {
            AppUserDetails current = active(userId);
            if (credential.startsWith(PersonalAccessTokenService.TOKEN_PREFIX)) {
              var resolved = personalTokens.resolveToken(credential);
              if (resolved == null || !userId.equals(resolved.userId())) throw unauthorized();
              if (!PatScopePolicy.allows(resolved.scopes(), "GET", requestPath)) {
                throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "PAT scope does not permit this action");
              }
            } else if (!jwt.isAccessTokenValid(
                    credential, current.getUser().getTokenInvalidatedAt())
                || !userId.equals(jwt.extractUserId(credential))) {
              throw unauthorized();
            }
            return current;
          };
    }
    Runnable check = () -> resourceAccess.accept(identity.get());
    check.run();
    return check;
  }

  private AppUserDetails active(String userId) {
    try {
      var user = users.loadUserById(userId);
      if (!(user instanceof AppUserDetails current)
          || !user.isEnabled()
          || !user.isAccountNonLocked()) throw unauthorized();
      return current;
    } catch (UsernameNotFoundException missing) {
      throw unauthorized();
    }
  }

  private static ResponseStatusException unauthorized() {
    return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Valid SSE token or JWT required");
  }
}
