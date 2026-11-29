package com.opspilot.auth;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class AesGcmCryptoService {
  private final SecureRandom random = new SecureRandom();
  private final SecretKeySpec key;

  public AesGcmCryptoService(@Value("${opspilot.credentials-key}") String encodedKey) {
    key = new SecretKeySpec(requireKey(encodedKey, "OPSPILOT_CREDENTIALS_KEY"), "AES");
  }

  static byte[] requireKey(String encoded, String name) {
    try {
      byte[] decoded = Base64.getDecoder().decode(encoded);
      if (decoded.length == 32) {
        return decoded;
      }
    } catch (IllegalArgumentException ignored) {
      // Configuration error below deliberately omits key material.
    }
    throw new IllegalArgumentException(name + " must be a Base64-encoded 32-byte key");
  }

  public record Encrypted(String ciphertext, String iv) {}

  public Encrypted encrypt(String secret, String binding) {
    var iv = new byte[12];
    random.nextBytes(iv);
    return new Encrypted(
        Base64.getEncoder()
            .encodeToString(
                transform(
                    Cipher.ENCRYPT_MODE, iv, secret.getBytes(StandardCharsets.UTF_8), binding)),
        Base64.getEncoder().encodeToString(iv));
  }

  public String decrypt(String ciphertext, String iv, String binding) {
    return new String(
        transform(
            Cipher.DECRYPT_MODE,
            Base64.getDecoder().decode(iv),
            Base64.getDecoder().decode(ciphertext),
            binding),
        StandardCharsets.UTF_8);
  }

  private byte[] transform(int mode, byte[] iv, byte[] value, String binding) {
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(mode, key, new GCMParameterSpec(128, iv));
      cipher.updateAAD(binding.getBytes(StandardCharsets.UTF_8));
      return cipher.doFinal(value);
    } catch (GeneralSecurityException error) {
      throw new IllegalStateException("Credential encryption operation failed", error);
    }
  }
}
