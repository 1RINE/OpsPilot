package com.opspilot.ssh;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Instant;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

final class TerminalSocket {
  private final WebSocketSession socket;
  private final ObjectMapper json;
  private final Instant expiresAt;
  private final ArrayBlockingQueue<Object> outgoing = new ArrayBlockingQueue<>(192);
  private final AtomicBoolean closing = new AtomicBoolean();

  TerminalSocket(WebSocketSession socket, ObjectMapper json, Instant expiresAt) {
    this.socket = socket;
    this.json = json;
    this.expiresAt = expiresAt;
  }

  String id() {
    return socket.getId();
  }

  boolean expired() {
    return !expiresAt.isAfter(Instant.now());
  }

  void send(Object message) {
    if (!closing.get() && !outgoing.offer(message)) {
      close(CloseStatus.SESSION_NOT_RELIABLE);
    }
  }

  void close(CloseStatus status) {
    if (closing.compareAndSet(false, true)) {
      outgoing.clear();
      outgoing.offer(status);
    }
  }

  void start(Runnable onClosed) {
    Thread.startVirtualThread(
        () -> {
          try {
            while (socket.isOpen()) {
              Object message = outgoing.take();
              if (message instanceof CloseStatus status) {
                socket.close(status);
                return;
              }
              socket.sendMessage(new TextMessage(json.writeValueAsString(message)));
            }
          } catch (IOException | IllegalStateException ignored) {
            // A client can disconnect independently of the shell.
          } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
          } finally {
            try {
              if (socket.isOpen()) {
                socket.close();
              }
            } catch (IOException ignored) {
              // There is no client left to notify.
            } finally {
              onClosed.run();
            }
          }
        });
  }
}
