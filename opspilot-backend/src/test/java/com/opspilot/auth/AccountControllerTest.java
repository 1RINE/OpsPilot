package com.opspilot.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.opspilot.common.Api;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;

class AccountControllerTest {
  private static Jwt jwtFor(long userId) {
    return Jwt.withTokenValue("test-token")
        .header("alg", "HS256")
        .subject(Long.toString(userId))
        .claim("username", "admin")
        .issuedAt(Instant.now())
        .expiresAt(Instant.now().plusSeconds(3600))
        .build();
  }

  @Test
  void updatesProfileAndValidatesAvatarFormat() {
    var users = mock(UserMapper.class);
    var passwords = new BCryptPasswordEncoder();
    var llm = mock(LlmSettingsService.class);
    var controller = new AccountController(users, passwords, llm);

    when(users.updateProfile(eq(1L), eq("Ops Lead"), eq("data:image/png;base64,AAAA")))
        .thenReturn(1);
    when(users.findProfile(1L))
        .thenReturn(
            new UserMapper.Profile(
                1L, "admin", "Ops Lead", "data:image/png;base64,AAAA", Instant.EPOCH));

    var updated =
        controller.updateProfile(
            jwtFor(1L),
            new AccountController.ProfileInput("  Ops Lead  ", "data:image/png;base64,AAAA"));
    assertThat(updated.data().displayName()).isEqualTo("Ops Lead");
    assertThat(updated.data().avatarData()).isEqualTo("data:image/png;base64,AAAA");

    assertThatThrownBy(
            () ->
                controller.updateProfile(
                    jwtFor(1L),
                    new AccountController.ProfileInput(
                        "admin", "data:image/svg+xml;base64,PHN2Zz4=")))
        .isInstanceOf(Api.Problem.class);
  }

  @Test
  void updatesPasswordOnlyWhenCurrentPasswordMatches() {
    var users = mock(UserMapper.class);
    var passwords = new BCryptPasswordEncoder();
    var llm = mock(LlmSettingsService.class);
    var controller = new AccountController(users, passwords, llm);

    String initialHash = passwords.encode("current-pass-123");
    when(users.findById(1L)).thenReturn(new UserMapper.User(1L, "admin", initialHash));
    when(users.updatePassword(anyLong(), any())).thenReturn(1);

    assertThatThrownBy(
            () ->
                controller.updatePassword(
                    jwtFor(1L), new AccountController.PasswordInput("wrong-pass", "new-password-1")))
        .isInstanceOf(Api.Problem.class);

    assertThatThrownBy(
            () ->
                controller.updatePassword(
                    jwtFor(1L), new AccountController.PasswordInput("current-pass-123", "short")))
        .isInstanceOf(Api.Problem.class);

    var ok =
        controller.updatePassword(
            jwtFor(1L), new AccountController.PasswordInput("current-pass-123", "new-password-123"));
    assertThat(ok.data()).isTrue();
    verify(users).updatePassword(eq(1L), any());
  }
}
