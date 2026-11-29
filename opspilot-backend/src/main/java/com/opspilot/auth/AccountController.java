package com.opspilot.auth;

import com.opspilot.common.Api;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/account")
public class AccountController {
  private static final int MAX_AVATAR_LENGTH = 524_288;
  private static final Pattern AVATAR_DATA_URL =
      Pattern.compile("^data:image/(png|jpeg|webp);base64,[A-Za-z0-9+/=]+$");

  private final UserMapper users;
  private final BCryptPasswordEncoder passwords;
  private final LlmSettingsService llmSettings;

  public AccountController(
      UserMapper users, BCryptPasswordEncoder passwords, LlmSettingsService llmSettings) {
    this.users = users;
    this.passwords = passwords;
    this.llmSettings = llmSettings;
  }

  public record ProfileView(
      long id, String username, String displayName, String avatarData, Instant createdAt) {}

  public record ProfileInput(
      @Size(max = 64) String displayName, @Size(max = 600000) String avatarData) {}

  public record PasswordInput(
      @NotBlank @Size(max = 72) String currentPassword,
      @NotBlank @Size(max = 72) String newPassword) {}

  public record LlmSettingsInput(
      @Size(max = 512) String apiBaseUrl,
      @Size(max = 512) String apiKey,
      boolean clearApiKey,
      @Size(max = 120) String modelName) {}

  @GetMapping("/profile")
  Api.Response<ProfileView> profile(@AuthenticationPrincipal Jwt jwt) {
    return new Api.Response<>(requireProfile(AuthController.owner(jwt)));
  }

  @PutMapping("/profile")
  Api.Response<ProfileView> updateProfile(
      @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody ProfileInput input) {
    long owner = AuthController.owner(jwt);
    String displayName = normalizeDisplayName(input.displayName());
    String avatarData = normalizeAvatar(input.avatarData());
    if (users.updateProfile(owner, displayName, avatarData) != 1) {
      throw new Api.Problem(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "请重新登录");
    }
    return new Api.Response<>(requireProfile(owner));
  }

  @PutMapping("/password")
  Api.Response<Boolean> updatePassword(
      @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody PasswordInput input) {
    long owner = AuthController.owner(jwt);
    var user = users.findById(owner);
    if (user == null) {
      throw new Api.Problem(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "请重新登录");
    }
    if (input.currentPassword().getBytes(StandardCharsets.UTF_8).length > 72
        || !passwords.matches(input.currentPassword(), user.passwordHash())) {
      throw new Api.Problem(HttpStatus.BAD_REQUEST, "INVALID_PASSWORD", "当前密码不正确");
    }
    String next = input.newPassword();
    if (next.length() < 8 || next.getBytes(StandardCharsets.UTF_8).length > 72) {
      throw Api.badInput("新密码长度须在 8 到 72 字节之间");
    }
    if (users.updatePassword(owner, passwords.encode(next)) != 1) {
      throw new Api.Problem(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "请重新登录");
    }
    return new Api.Response<>(true);
  }

  @GetMapping("/llm-settings")
  Api.Response<LlmSettingsService.SettingsView> llmSettings(@AuthenticationPrincipal Jwt jwt) {
    return new Api.Response<>(llmSettings.getView(AuthController.owner(jwt)));
  }

  @PutMapping("/llm-settings")
  Api.Response<LlmSettingsService.SettingsView> updateLlmSettings(
      @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody LlmSettingsInput input) {
    return new Api.Response<>(
        llmSettings.save(
            AuthController.owner(jwt),
            input.apiBaseUrl(),
            input.apiKey(),
            input.clearApiKey(),
            input.modelName()));
  }

  private ProfileView requireProfile(long owner) {
    var profile = users.findProfile(owner);
    if (profile == null) {
      throw new Api.Problem(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "请重新登录");
    }
    return new ProfileView(
        profile.id(),
        profile.username(),
        profile.displayName() == null ? "" : profile.displayName(),
        profile.avatarData() == null ? "" : profile.avatarData(),
        profile.createdAt());
  }

  private static String normalizeDisplayName(String raw) {
    if (raw == null || raw.isBlank()) return null;
    String trimmed = raw.strip();
    for (int i = 0; i < trimmed.length(); i++) {
      if (Character.isISOControl(trimmed.charAt(i))) {
        throw Api.badInput("显示名称包含无效字符");
      }
    }
    if (trimmed.length() > 64) {
      throw Api.badInput("显示名称不能超过 64 个字符");
    }
    return trimmed;
  }

  private static String normalizeAvatar(String raw) {
    if (raw == null || raw.isBlank()) return null;
    String trimmed = raw.strip();
    if (trimmed.length() > MAX_AVATAR_LENGTH) {
      throw Api.badInput("头像文件过大，请使用小于 512 KB 的图片");
    }
    if (!AVATAR_DATA_URL.matcher(trimmed).matches()) {
      throw Api.badInput("仅支持 PNG、JPEG 或 WebP 格式头像");
    }
    return trimmed;
  }
}
