package com.opspilot.auth;

import com.opspilot.common.Api;
import com.opspilot.ssh.SshSessions;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
  private final UserMapper users;
  private final BCryptPasswordEncoder passwords;
  private final JwtEncoder jwt;
  private final WsTickets tickets;
  private final SshSessions sessions;
  private final String dummyHash;

  public AuthController(
      UserMapper users,
      BCryptPasswordEncoder passwords,
      JwtEncoder jwt,
      WsTickets tickets,
      SshSessions sessions) {
    this.users = users;
    this.passwords = passwords;
    this.jwt = jwt;
    this.tickets = tickets;
    this.sessions = sessions;
    this.dummyHash = passwords.encode("unused-login-placeholder");
  }

  record Login(
      @NotBlank @Size(max = 64) String username, @NotBlank @Size(max = 72) String password) {}

  record Token(String accessToken, Instant expiresAt, String username) {}

  record TicketRequest(@Pattern(regexp = "[0-9a-f-]{36}") @NotBlank String sessionId) {}

  record Ticket(String ticket) {}

  @PostMapping("/login")
  Api.Response<Token> login(@Valid @RequestBody Login input) {
    var user = users.findActive(input.username());
    if (input.password().getBytes(StandardCharsets.UTF_8).length > 72
        || !passwords.matches(input.password(), user == null ? dummyHash : user.passwordHash())
        || user == null) {
      throw new Api.Problem(HttpStatus.UNAUTHORIZED, "LOGIN_FAILED", "账号或密码错误");
    }
    return new Api.Response<>(issue(user.id(), user.username()));
  }

  @PostMapping("/renew")
  Api.Response<Token> renew(@AuthenticationPrincipal Jwt current) {
    var user = users.findActive(current.getClaimAsString("username"));
    if (user == null
        || user.id() != owner(current)
        || !current.getExpiresAt().isAfter(Instant.now())) {
      throw new Api.Problem(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "请重新登录");
    }
    return new Api.Response<>(issue(user.id(), user.username()));
  }

  @PostMapping("/ws-ticket")
  Api.Response<Ticket> wsTicket(
      @AuthenticationPrincipal Jwt current, @Valid @RequestBody TicketRequest input) {
    long owner = owner(current);
    sessions.requireActive(owner, input.sessionId());
    return new Api.Response<>(
        new Ticket(tickets.issue(owner, input.sessionId(), current.getExpiresAt())));
  }

  public static long owner(Jwt jwt) {
    return Long.parseLong(jwt.getSubject());
  }

  private Token issue(long userId, String username) {
    var now = Instant.now();
    var expires = now.plus(8, ChronoUnit.HOURS);
    var claims =
        JwtClaimsSet.builder()
            .issuer(SecurityConfig.ISSUER)
            .subject(Long.toString(userId))
            .issuedAt(now)
            .expiresAt(expires)
            .claim("username", username)
            .build();
    var headers = JwsHeader.with(MacAlgorithm.HS256).build();
    return new Token(
        jwt.encode(JwtEncoderParameters.from(headers, claims)).getTokenValue(), expires, username);
  }

  @Bean
  ApplicationRunner bootstrap(
      @Value("${opspilot.bootstrap-user}") String username,
      @Value("${opspilot.bootstrap-password}") String password) {
    return args -> {
      if (users.count() != 0) {
        return;
      }
      if (!username.matches("[A-Za-z0-9_.-]{1,64}")
          || password.length() < 12
          || password.getBytes(StandardCharsets.UTF_8).length > 72) {
        throw new IllegalStateException(
            "Set OPSPILOT_BOOTSTRAP_USER and a 12–72 byte OPSPILOT_BOOTSTRAP_PASSWORD");
      }
      users.create(username, passwords.encode(password));
    };
  }
}
