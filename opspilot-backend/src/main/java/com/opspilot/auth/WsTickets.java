package com.opspilot.auth;

import com.opspilot.common.Api;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class WsTickets {
  private static final Duration TTL = Duration.ofSeconds(30);
  private final SecureRandom random = new SecureRandom();
  private final Map<String, Grant> pending = new HashMap<>();

  public record Grant(long owner, String sessionId, Instant expiresAt, Instant authExpiresAt) {}

  public synchronized String issue(long owner, String sessionId, Instant authExpiresAt) {
    prune();
    if (pending.size() >= 2048) {
      throw new Api.Problem(HttpStatus.TOO_MANY_REQUESTS, "TICKET_LIMIT", "终端连接请求过多");
    }
    var bytes = new byte[32];
    random.nextBytes(bytes);
    String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    pending.put(token, new Grant(owner, sessionId, Instant.now().plus(TTL), authExpiresAt));
    return token;
  }

  public synchronized Grant consume(String token, String sessionId) {
    var grant = pending.remove(token);
    var now = Instant.now();
    if (grant == null
        || !grant.sessionId().equals(sessionId)
        || !grant.expiresAt().isAfter(now)
        || !grant.authExpiresAt().isAfter(now)) {
      return null;
    }
    return grant;
  }

  @Scheduled(fixedDelay = 30000)
  synchronized void prune() {
    Instant now = Instant.now();
    pending
        .values()
        .removeIf(grant -> !grant.expiresAt().isAfter(now) || !grant.authExpiresAt().isAfter(now));
  }
}
