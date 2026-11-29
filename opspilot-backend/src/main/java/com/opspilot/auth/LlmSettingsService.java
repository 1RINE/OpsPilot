package com.opspilot.auth;

import com.opspilot.common.Api;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class LlmSettingsService {
  private final JdbcTemplate db;
  private final AesGcmCryptoService crypto;
  private final String envBaseUrl;
  private final String envApiKey;
  private final String envModel;

  public LlmSettingsService(
      JdbcTemplate db,
      AesGcmCryptoService crypto,
      @Value("${OPSPILOT_ANTHROPIC_BASE_URL:https://api.anthropic.com}") String envBaseUrl,
      @Value("${OPSPILOT_ANTHROPIC_KEY:}") String envApiKey,
      @Value("${OPSPILOT_MODEL:claude-sonnet-4-5}") String envModel) {
    this.db = db;
    this.crypto = crypto;
    this.envBaseUrl = stripTrailingSlashes(envBaseUrl == null ? "https://api.anthropic.com" : envBaseUrl.strip());
    this.envApiKey = envApiKey == null ? "" : envApiKey.strip();
    this.envModel = (envModel == null || envModel.isBlank()) ? "claude-sonnet-4-5" : envModel.strip();
  }

  public record SettingsView(
      String apiBaseUrl,
      boolean hasApiKey,
      String apiKeyHint,
      String modelName,
      String defaultBaseUrl,
      String defaultModel,
      boolean envFallbackAvailable) {}

  public record ResolvedConfig(
      String apiBaseUrl, String apiKey, String modelName, boolean fromUserSettings) {}

  public SettingsView getView(long userId) {
    var row = findRow(userId);
    if (row == null) {
      return new SettingsView("", false, "", "", envBaseUrl, envModel, !envApiKey.isBlank());
    }
    String baseUrl = stringOrEmpty(row.get("api_base_url"));
    String hint = stringOrEmpty(row.get("api_key_hint"));
    String encrypted = stringOrEmpty(row.get("encrypted_api_key"));
    String model = stringOrEmpty(row.get("model_name"));
    return new SettingsView(
        baseUrl, !encrypted.isBlank(), hint, model, envBaseUrl, envModel, !envApiKey.isBlank());
  }

  public SettingsView save(
      long userId, String apiBaseUrl, String apiKey, boolean clearApiKey, String modelName) {
    String normalizedUrl = normalizeBaseUrl(apiBaseUrl);
    String normalizedModel = normalizeModelName(modelName);
    var existing = findRow(userId);
    String ciphertext = existing == null ? null : (String) existing.get("encrypted_api_key");
    String iv = existing == null ? null : (String) existing.get("api_key_iv");
    String hint = existing == null ? null : (String) existing.get("api_key_hint");

    if (clearApiKey) {
      ciphertext = null;
      iv = null;
      hint = null;
    } else if (apiKey != null && !apiKey.isBlank()) {
      String cleanKey = apiKey.strip();
      if (cleanKey.length() > 512 || containsControlOrWhitespace(cleanKey)) {
        throw Api.badInput("API Key 格式无效");
      }
      var encrypted = crypto.encrypt(cleanKey, aad(userId));
      ciphertext = encrypted.ciphertext();
      iv = encrypted.iv();
      hint = maskKey(cleanKey);
    }

    db.update(
        """
        INSERT INTO user_llm_settings (user_id, api_base_url, encrypted_api_key, api_key_iv, api_key_hint, model_name)
        VALUES (?, ?, ?, ?, ?, ?)
        ON DUPLICATE KEY UPDATE
          api_base_url = VALUES(api_base_url),
          encrypted_api_key = VALUES(encrypted_api_key),
          api_key_iv = VALUES(api_key_iv),
          api_key_hint = VALUES(api_key_hint),
          model_name = VALUES(model_name)
        """,
        userId,
        normalizedUrl,
        ciphertext,
        iv,
        hint,
        normalizedModel);
    return getView(userId);
  }

  public ResolvedConfig resolve(long userId) {
    var row = findRow(userId);
    if (row == null) {
      return new ResolvedConfig(envBaseUrl, envApiKey, envModel, false);
    }
    String dbUrl = stringOrEmpty(row.get("api_base_url"));
    String dbModel = stringOrEmpty(row.get("model_name"));
    String encrypted = stringOrEmpty(row.get("encrypted_api_key"));
    String iv = stringOrEmpty(row.get("api_key_iv"));
    String key = encrypted.isBlank() || iv.isBlank() ? envApiKey : crypto.decrypt(encrypted, iv, aad(userId));
    String baseUrl = dbUrl.isBlank() ? envBaseUrl : dbUrl;
    String model = dbModel.isBlank() ? envModel : dbModel;
    boolean custom = !encrypted.isBlank() || !dbUrl.isBlank() || !dbModel.isBlank();
    return new ResolvedConfig(baseUrl, key, model, custom);
  }

  public boolean hasCustomKey(long userId) {
    var row = findRow(userId);
    return row != null && !stringOrEmpty(row.get("encrypted_api_key")).isBlank();
  }

  public String customModel(long userId) {
    var row = findRow(userId);
    if (row == null) return null;
    String model = stringOrEmpty(row.get("model_name"));
    return model.isBlank() ? null : model;
  }

  private Map<String, Object> findRow(long userId) {
    List<Map<String, Object>> rows =
        db.queryForList(
            "SELECT api_base_url, encrypted_api_key, api_key_iv, api_key_hint, model_name FROM user_llm_settings WHERE user_id = ?",
            userId);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private static String aad(long userId) {
    return "user:" + userId + "\nllm_api_key";
  }

  private static String normalizeBaseUrl(String raw) {
    if (raw == null || raw.isBlank()) return null;
    String trimmed = raw.strip();
    if (trimmed.length() > 512 || containsControlOrWhitespace(trimmed)) {
      throw Api.badInput("API 网址格式无效");
    }
    URI uri;
    try {
      uri = URI.create(trimmed);
    } catch (IllegalArgumentException error) {
      throw Api.badInput("API 网址格式无效");
    }
    String scheme = uri.getScheme();
    if (scheme == null
        || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))
        || uri.getHost() == null
        || uri.getHost().isBlank()) {
      throw Api.badInput("API 网址须以 http:// 或 https:// 开头");
    }
    return stripTrailingSlashes(trimmed);
  }

  private static String normalizeModelName(String raw) {
    if (raw == null || raw.isBlank()) return null;
    String trimmed = raw.strip();
    if (trimmed.length() > 120 || containsControlOrWhitespace(trimmed)) {
      throw Api.badInput("模型名称格式无效");
    }
    return trimmed;
  }

  private static String stripTrailingSlashes(String value) {
    int end = value.length();
    while (end > 0 && value.charAt(end - 1) == '/') {
      end--;
    }
    return end == 0 ? value : value.substring(0, end);
  }

  private static boolean containsControlOrWhitespace(String value) {
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (Character.isWhitespace(c) || Character.isISOControl(c)) {
        return true;
      }
    }
    return false;
  }

  static String maskKey(String key) {
    if (key.length() >= 12) {
      return key.substring(0, 4) + "••••" + key.substring(key.length() - 4);
    }
    if (key.length() >= 4) {
      return "••••" + key.substring(key.length() - 4);
    }
    return "••••";
  }

  private static String stringOrEmpty(Object value) {
    return value == null ? "" : value.toString();
  }
}
