package com.opspilot.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Base64;
import org.junit.jupiter.api.Test;

class AesGcmCryptoServiceTest {
  @Test
  void encryptsWithFreshIvsAndAuthenticatesCredentialBinding() {
    var crypto = new AesGcmCryptoService(Base64.getEncoder().encodeToString(new byte[32]));
    var first = crypto.encrypt("示例口令", "user:1/host:2/password");
    var second = crypto.encrypt("示例口令", "user:1/host:2/password");

    assertThat(first.iv()).isNotEqualTo(second.iv());
    assertThat(first.ciphertext()).isNotEqualTo(second.ciphertext());
    assertThat(crypto.decrypt(first.ciphertext(), first.iv(), "user:1/host:2/password"))
        .isEqualTo("示例口令");
    assertThatThrownBy(
            () -> crypto.decrypt(first.ciphertext(), first.iv(), "user:2/host:2/password"))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void rejectsMalformedOrShortKey() {
    assertThatThrownBy(() -> new AesGcmCryptoService("!"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new AesGcmCryptoService("AAAA"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
