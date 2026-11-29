package com.opspilot.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import com.opspilot.common.Api;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
public class SecurityConfig {
  static final String ISSUER = "opspilot";

  @Bean
  SecretKeySpec jwtSecret(@Value("${opspilot.jwt-key}") String encoded) {
    return new SecretKeySpec(
        AesGcmCryptoService.requireKey(encoded, "OPSPILOT_JWT_KEY"), "HmacSHA256");
  }

  @Bean
  JwtEncoder jwtEncoder(SecretKeySpec jwtSecret) {
    return new NimbusJwtEncoder(new ImmutableSecret<>(jwtSecret));
  }

  @Bean
  JwtDecoder jwtDecoder(SecretKeySpec jwtSecret) {
    var decoder =
        NimbusJwtDecoder.withSecretKey(jwtSecret).macAlgorithm(MacAlgorithm.HS256).build();
    decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(ISSUER));
    return decoder;
  }

  @Bean
  BCryptPasswordEncoder passwordEncoder() {
    return new BCryptPasswordEncoder();
  }

  @Bean
  SecurityFilterChain security(HttpSecurity http, ObjectMapper json) throws Exception {
    return http.csrf(AbstractHttpConfigurer::disable)
        .sessionManagement(config -> config.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(
            config ->
                config
                    .requestMatchers("/api/auth/login", "/ws/terminal", "/ws/agent")
                    .permitAll()
                    .anyRequest()
                    .authenticated())
        .oauth2ResourceServer(config -> config.jwt(jwt -> {}))
        .exceptionHandling(
            config ->
                config.authenticationEntryPoint(
                    (request, response, error) -> {
                      response.setStatus(401);
                      response.setContentType("application/json");
                      json.writeValue(
                          response.getOutputStream(), new Api.Failure("UNAUTHORIZED", "请重新登录"));
                    }))
        .build();
  }
}
