package com.opspilot.ssh;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.auth.WsTickets;
import com.opspilot.common.Api;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.SubProtocolCapable;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

@Component
class TerminalWebSocket extends TextWebSocketHandler implements SubProtocolCapable {
  private final WsTickets tickets;
  private final SshSessions sessions;
  private final ObjectMapper json;

  TerminalWebSocket(WsTickets tickets, SshSessions sessions, ObjectMapper json) {
    this.tickets = tickets;
    this.sessions = sessions;
    this.json = json;
  }

  @Override
  public List<String> getSubProtocols() {
    return List.of("opspilot.terminal");
  }

  HandshakeInterceptor handshake() {
    return new HandshakeInterceptor() {
      @Override
      public boolean beforeHandshake(
          ServerHttpRequest request,
          ServerHttpResponse response,
          WebSocketHandler handler,
          Map<String, Object> attributes) {
        var query = UriComponentsBuilder.fromUri(request.getURI()).build().getQueryParams();
        String sessionId = query.getFirst("session");
        List<String> tokens = request.getHeaders().getOrEmpty("Sec-WebSocket-Protocol");
        String ticket =
            tokens.stream()
                .flatMap(value -> List.of(value.split(",")).stream())
                .map(String::strip)
                .filter(value -> value.startsWith("ticket."))
                .map(value -> value.substring("ticket.".length()))
                .findFirst()
                .orElse(null);
        var grant = tickets.consume(ticket, sessionId);
        if (grant == null) {
          response.setStatusCode(HttpStatus.UNAUTHORIZED);
          return false;
        }
        try {
          String offset = query.getFirst("offset");
          attributes.put("offset", offset == null ? 0L : Long.parseLong(offset));
          attributes.put("terminal", sessions.getActive(grant.owner(), sessionId));
          attributes.put("grant", grant);
          return true;
        } catch (NumberFormatException error) {
          response.setStatusCode(HttpStatus.BAD_REQUEST);
          return false;
        } catch (Api.Problem error) {
          response.setStatusCode(HttpStatus.NOT_FOUND);
          return false;
        }
      }

      @Override
      public void afterHandshake(
          ServerHttpRequest request,
          ServerHttpResponse response,
          WebSocketHandler handler,
          Exception error) {}
    };
  }

  @Override
  public void afterConnectionEstablished(WebSocketSession connection) {
    connection.setTextMessageSizeLimit(32768);
    var terminal = (ManagedTerminal) connection.getAttributes().get("terminal");
    var grant = (WsTickets.Grant) connection.getAttributes().get("grant");
    var socket =
        new TerminalSocket(
            new ConcurrentWebSocketSessionDecorator(connection, 5000, 1048576),
            json,
            grant.authExpiresAt());
    connection.getAttributes().put("socket", socket);
    try {
      terminal.attach(socket, (long) connection.getAttributes().get("offset"));
    } catch (IllegalArgumentException | IllegalStateException error) {
      socket.close(CloseStatus.POLICY_VIOLATION);
    }
    socket.start(() -> terminal.detach(socket));
  }

  @Override
  protected void handleTextMessage(WebSocketSession connection, TextMessage message) {
    var terminal = (ManagedTerminal) connection.getAttributes().get("terminal");
    var socket = (TerminalSocket) connection.getAttributes().get("socket");
    try {
      if (socket.expired()) {
        socket.close(CloseStatus.POLICY_VIOLATION);
        return;
      }
      var request = json.readTree(message.getPayload());
      if (request == null) {
        return;
      }
      switch (request.path("type").asText()) {
        case "ping" -> socket.send(Map.of("type", "pong"));
        case "unsubscribe" -> socket.close(CloseStatus.NORMAL);
        case "takeControl" -> terminal.takeControl(socket);
        case "input" -> {
          var data = request.path("data");
          if (data.isTextual() && data.textValue().length() <= 8192) {
            terminal.input(socket, data.textValue(), 0, 0);
          }
        }
        case "resize" -> {
          int cols = request.path("cols").asInt();
          int rows = request.path("rows").asInt();
          if (cols >= 2 && cols <= 500 && rows >= 2 && rows <= 250) {
            terminal.input(socket, null, cols, rows);
          }
        }
        default -> socket.send(Map.of("type", "notice", "message", "终端消息类型无效"));
      }
    } catch (JsonProcessingException error) {
      socket.close(CloseStatus.BAD_DATA);
    }
  }

  @Override
  public void afterConnectionClosed(WebSocketSession connection, CloseStatus status) {
    var terminal = (ManagedTerminal) connection.getAttributes().get("terminal");
    var socket = (TerminalSocket) connection.getAttributes().get("socket");
    if (socket != null) {
      terminal.detach(socket);
    }
  }
}

@Configuration
@EnableWebSocket
class TerminalWebSocketConfig implements WebSocketConfigurer {
  private final TerminalWebSocket handler;

  TerminalWebSocketConfig(TerminalWebSocket handler) {
    this.handler = handler;
  }

  @Override
  public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
    registry.addHandler(handler, "/ws/terminal").addInterceptors(handler.handshake());
  }
}
