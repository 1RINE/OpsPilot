package com.opspilot.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.auth.AuthController;
import com.opspilot.auth.WsTickets;
import com.opspilot.common.Api;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.*;
import org.springframework.http.server.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.socket.*;
import org.springframework.web.socket.config.annotation.*;
import org.springframework.web.socket.handler.*;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

@Component
class AgentPush extends TextWebSocketHandler implements SubProtocolCapable {
  private static final class StreamState {
    final String callId;
    final StringBuilder thinking = new StringBuilder();
    final StringBuilder text = new StringBuilder();
    volatile String tool = "";

    StreamState(String callId) {
      this.callId = callId;
    }
  }

  private final WsTickets tickets;
  private final AgentStore store;
  private final ObjectMapper json;
  private final Map<String, WebSocketSession> clients = new ConcurrentHashMap<>();
  private final Map<String, StreamState> activeStreams = new ConcurrentHashMap<>();

  AgentPush(WsTickets tickets, AgentStore store, ObjectMapper json) {
    this.tickets = tickets;
    this.store = store;
    this.json = json;
  }

  @Override
  public List<String> getSubProtocols() {
    return List.of("opspilot.agent");
  }

  HandshakeInterceptor handshake() {
    return new HandshakeInterceptor() {
      public boolean beforeHandshake(
          ServerHttpRequest request,
          ServerHttpResponse response,
          WebSocketHandler handler,
          Map<String, Object> attributes) {
        String task =
            UriComponentsBuilder.fromUri(request.getURI())
                .build()
                .getQueryParams()
                .getFirst("task");
        String token =
            request.getHeaders().getOrEmpty("Sec-WebSocket-Protocol").stream()
                .flatMap(value -> Arrays.stream(value.split(",")))
                .map(String::strip)
                .filter(value -> value.startsWith("ticket."))
                .map(value -> value.substring(7))
                .findFirst()
                .orElse(null);
        var grant = tickets.consume(token, "agent:" + task);
        if (grant == null) {
          response.setStatusCode(HttpStatus.UNAUTHORIZED);
          return false;
        }
        try {
          store.require(grant.owner(), task);
        } catch (Api.Problem problem) {
          response.setStatusCode(HttpStatus.NOT_FOUND);
          return false;
        }
        attributes.put("grant", grant);
        attributes.put("task", task);
        return true;
      }

      public void afterHandshake(
          ServerHttpRequest request,
          ServerHttpResponse response,
          WebSocketHandler handler,
          Exception error) {}
    };
  }

  @Override
  public void afterConnectionEstablished(WebSocketSession session) {
    var wrapped = new ConcurrentWebSocketSessionDecorator(session, 3000, 65536);
    clients.put(session.getId(), wrapped);
    Object task = wrapped.getAttributes().get("task");
    if (task instanceof String taskId) {
      sendStreamSnapshot(wrapped, taskId);
    }
  }

  @Override
  public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
    clients.remove(session.getId());
  }

  @Override
  protected void handleTextMessage(WebSocketSession connection, TextMessage message)
      throws Exception {
    var client = clients.get(connection.getId());
    if (client == null) return;
    var grant = (WsTickets.Grant) client.getAttributes().get("grant");
    if (!grant.authExpiresAt().isAfter(java.time.Instant.now())) {
      client.close(CloseStatus.POLICY_VIOLATION);
      return;
    }
    try {
      var frame = json.readTree(message.getPayload());
      switch (frame.path("type").asText()) {
        case "ping" -> client.sendMessage(new TextMessage("{\"type\":\"pong\"}"));
        case "unsubscribe" -> client.getAttributes().put("subscribed", false);
        case "subscribe" -> {
          String task = frame.path("taskId").asText();
          store.require(grant.owner(), task);
          client.getAttributes().put("task", task);
          client.getAttributes().put("subscribed", true);
          publish(task);
          sendStreamSnapshot(client, task);
        }
        default ->
            client.sendMessage(new TextMessage("{\"type\":\"error\",\"message\":\"不支持的消息类型\"}"));
      }
    } catch (Exception error) {
      client.sendMessage(new TextMessage("{\"type\":\"error\",\"message\":\"消息无效或无权订阅\"}"));
    }
  }

  void publishStreamDelta(
      String taskId, String callId, String kind, String delta, String tool) {
    if (taskId == null || callId == null) return;
    String safeDelta = delta == null ? "" : delta;
    String safeTool = tool == null ? "" : tool;
    if (safeDelta.isEmpty() && !"tool".equals(kind)) return;

    var state =
        activeStreams.compute(
            taskId,
            (ignored, current) ->
                current != null && callId.equals(current.callId)
                    ? current
                    : new StreamState(callId));
    synchronized (state) {
      if ("thinking".equals(kind)) state.thinking.append(safeDelta);
      else if ("text".equals(kind)) state.text.append(safeDelta);
      if (!safeTool.isEmpty()) state.tool = safeTool;
    }

    try {
      String payload =
          json.writeValueAsString(
              Map.of(
                  "type",
                  "stream_delta",
                  "taskId",
                  taskId,
                  "callId",
                  callId,
                  "kind",
                  kind,
                  "delta",
                  safeDelta,
                  "tool",
                  safeTool));
      broadcastFrame(taskId, payload);
    } catch (Exception ignored) {
    }
  }

  void clearStream(String taskId, String callId) {
    clearStream(taskId, callId, true);
  }

  void clearStream(String taskId, String callId, boolean broadcast) {
    if (taskId == null) return;
    if (callId == null) {
      activeStreams.remove(taskId);
    } else {
      activeStreams.computeIfPresent(
          taskId, (ignored, current) -> callId.equals(current.callId) ? null : current);
    }
    if (!broadcast) return;
    try {
      String payload =
          json.writeValueAsString(
              Map.of(
                  "type",
                  "stream_end",
                  "taskId",
                  taskId,
                  "callId",
                  callId == null ? "" : callId));
      broadcastFrame(taskId, payload);
    } catch (Exception ignored) {
    }
  }

  private void sendStreamSnapshot(WebSocketSession client, String taskId) {
    var state = activeStreams.get(taskId);
    if (state == null) return;
    var grant = (WsTickets.Grant) client.getAttributes().get("grant");
    if (grant == null || !grant.authExpiresAt().isAfter(java.time.Instant.now())) return;
    try {
      String thinking;
      String text;
      String tool;
      synchronized (state) {
        thinking = state.thinking.toString();
        text = state.text.toString();
        tool = state.tool;
      }
      client.sendMessage(
          new TextMessage(
              json.writeValueAsString(
                  Map.of(
                      "type",
                      "stream_snapshot",
                      "taskId",
                      taskId,
                      "callId",
                      state.callId,
                      "thinking",
                      thinking,
                      "text",
                      text,
                      "tool",
                      tool))));
    } catch (Exception ignored) {
    }
  }

  private void broadcastFrame(String taskId, String payload) {
    for (var client : clients.values()) {
      if (!taskId.equals(client.getAttributes().get("task"))
          || Boolean.FALSE.equals(client.getAttributes().get("subscribed"))) continue;
      try {
        var grant = (WsTickets.Grant) client.getAttributes().get("grant");
        if (grant == null || !grant.authExpiresAt().isAfter(java.time.Instant.now())) {
          client.close(CloseStatus.POLICY_VIOLATION);
          continue;
        }
        client.sendMessage(new TextMessage(payload));
      } catch (Exception error) {
        clients.remove(client.getId());
        try {
          client.close();
        } catch (Exception ignored) {
        }
      }
    }
  }

  void publish(String task) {
    publish(task, -1);
  }

  void publish(String task, long eventSeq) {
    for (var client : clients.values()) {
      if (!task.equals(client.getAttributes().get("task"))
          || Boolean.FALSE.equals(client.getAttributes().get("subscribed"))) continue;
      try {
        var grant = (WsTickets.Grant) client.getAttributes().get("grant");
        if (!grant.authExpiresAt().isAfter(java.time.Instant.now())) {
          client.close(CloseStatus.POLICY_VIOLATION);
          continue;
        }
        var snapshot = store.require(grant.owner(), task);
        long last = ((Number) snapshot.get("last_seq_no")).longValue();
        client.sendMessage(
            new TextMessage(
                json.writeValueAsString(
                    Map.of(
                        "type",
                        "events",
                        "taskId",
                        task,
                        "lastSeq",
                        last,
                        "events",
                        eventSeq < 0
                            ? List.of()
                            : store.events(grant.owner(), task, Math.max(0, eventSeq - 1), 1)))));
      } catch (Exception error) {
        clients.remove(client.getId());
        try {
          client.close();
        } catch (Exception ignored) {
        }
      }
    }
  }

  @Scheduled(fixedDelay = 15000)
  void heartbeat() {
    clients.values().stream()
        .map(client -> (String) client.getAttributes().get("task"))
        .distinct()
        .forEach(this::publish);
  }
}

@RestController
class AgentTicketController {
  private final AgentStore store;
  private final WsTickets tickets;

  AgentTicketController(AgentStore store, WsTickets tickets) {
    this.store = store;
    this.tickets = tickets;
  }

  @PostMapping("/api/tasks/{id}/ws-ticket")
  Object ticket(@AuthenticationPrincipal Jwt jwt, @PathVariable String id) {
    long owner = AuthController.owner(jwt);
    store.require(owner, id);
    return new Api.Response<>(
        Map.of("ticket", tickets.issue(owner, "agent:" + id, jwt.getExpiresAt())));
  }
}

@Configuration
@EnableWebSocket
class AgentPushConfig implements WebSocketConfigurer {
  private final AgentPush handler;

  AgentPushConfig(AgentPush handler) {
    this.handler = handler;
  }

  @Override
  public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
    registry.addHandler(handler, "/ws/agent").addInterceptors(handler.handshake());
  }
}
