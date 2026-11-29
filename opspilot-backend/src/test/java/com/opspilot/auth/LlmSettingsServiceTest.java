package com.opspilot.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.opspilot.common.Api;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class LlmSettingsServiceTest {
  @Test
  void encryptsAndMasksApiKeyAndPreservesExistingKeyWhenBlank() {
    var crypto = new AesGcmCryptoService(Base64.getEncoder().encodeToString(new byte[32]));
    var db = mock(JdbcTemplate.class);
    var storage = new HashMap<Long, Map<String, Object>>();
    when(db.queryForList(anyString(), any(Object[].class)))
        .thenAnswer(
            inv -> {
              long userId = ((Number) inv.getArgument(1)).longValue();
              var row = storage.get(userId);
              return row == null ? List.of() : List.of(row);
            });
    when(db.update(anyString(), any(), any(), any(), any(), any(), any()))
        .thenAnswer(
            inv -> {
              long userId = ((Number) inv.getArgument(1)).longValue();
              var row = new HashMap<String, Object>();
              row.put("api_base_url", inv.getArgument(2));
              row.put("encrypted_api_key", inv.getArgument(3));
              row.put("api_key_iv", inv.getArgument(4));
              row.put("api_key_hint", inv.getArgument(5));
              row.put("model_name", inv.getArgument(6));
              storage.put(userId, row);
              return 1;
            });

    var service =
        new LlmSettingsService(
            db, crypto, "https://api.anthropic.com", "", "claude-sonnet-4-5");

    assertThat(service.hasCustomKey(7L)).isFalse();
    var initial = service.getView(7L);
    assertThat(initial.hasApiKey()).isFalse();
    assertThat(initial.defaultBaseUrl()).isEqualTo("https://api.anthropic.com");

    var saved =
        service.save(
            7L,
            "https://proxy.example.com/anthropic/",
            "sk-ant-api03-secret-1234",
            false,
            "claude-opus-4-1");
    assertThat(saved.apiBaseUrl()).isEqualTo("https://proxy.example.com/anthropic");
    assertThat(saved.hasApiKey()).isTrue();
    assertThat(saved.apiKeyHint()).isEqualTo("sk-a••••1234");
    assertThat(saved.modelName()).isEqualTo("claude-opus-4-1");
    assertThat(service.hasCustomKey(7L)).isTrue();

    // Preserves encrypted key when apiKey is blank and clearApiKey is false
    var updatedUrl = service.save(7L, "https://relay.example.com", "", false, "claude-haiku-4-5");
    assertThat(updatedUrl.hasApiKey()).isTrue();
    assertThat(updatedUrl.apiKeyHint()).isEqualTo("sk-a••••1234");
    var resolved = service.resolve(7L);
    assertThat(resolved.apiBaseUrl()).isEqualTo("https://relay.example.com");
    assertThat(resolved.apiKey()).isEqualTo("sk-ant-api03-secret-1234");
    assertThat(resolved.modelName()).isEqualTo("claude-haiku-4-5");

    // Clears stored key when clearApiKey is true
    var cleared = service.save(7L, "https://relay.example.com", "", true, "");
    assertThat(cleared.hasApiKey()).isFalse();
    assertThat(cleared.apiKeyHint()).isEmpty();
    assertThat(service.hasCustomKey(7L)).isFalse();
  }

  @Test
  void rejectsInvalidBaseUrlOrWhitespaceInKey() {
    var crypto = new AesGcmCryptoService(Base64.getEncoder().encodeToString(new byte[32]));
    var db = mock(JdbcTemplate.class);
    var service = new LlmSettingsService(db, crypto, "https://api.anthropic.com", "", "claude-sonnet-4-5");

    assertThatThrownBy(() -> service.save(1L, "ftp://bad.example.com", "sk-123456", false, ""))
        .isInstanceOf(Api.Problem.class);
    assertThatThrownBy(() -> service.save(1L, "not a url", "sk-123456", false, ""))
        .isInstanceOf(Api.Problem.class);
    assertThatThrownBy(() -> service.save(1L, "https://api.anthropic.com", "sk bad key", false, ""))
        .isInstanceOf(Api.Problem.class);
  }
}
