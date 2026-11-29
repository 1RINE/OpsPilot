package com.opspilot.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class WsTicketsTest {
  @Test
  void tiesGrantsToOneUserAndOneSessionAndConsumesThemOnce() {
    var tickets = new WsTickets();
    var expiresAt = Instant.now().plusSeconds(60);
    String ticket = tickets.issue(101, "session-a", expiresAt);
    var grant = tickets.consume(ticket, "session-a");
    assertThat(grant.owner()).isEqualTo(101);
    assertThat(grant.sessionId()).isEqualTo("session-a");
    assertThat(tickets.consume(ticket, "session-a")).isNull();

    String wrongSession = tickets.issue(101, "session-a", expiresAt);
    assertThat(tickets.consume(wrongSession, "session-b")).isNull();
    String expiredAuth = tickets.issue(101, "session-a", Instant.now().minusSeconds(1));
    assertThat(tickets.consume(expiredAuth, "session-a")).isNull();
  }
}
