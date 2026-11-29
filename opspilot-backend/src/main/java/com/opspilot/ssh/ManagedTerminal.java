package com.opspilot.ssh;

import com.opspilot.host.SshConnector.Pty;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import org.springframework.web.socket.CloseStatus;

final class ManagedTerminal {
  private static final int CHUNK_SIZE = 8192;

  private final String id;
  private final long owner;
  private final Pty pty;
  private final TerminalRingBuffer output = new TerminalRingBuffer(512 * 1024);
  private final Map<String, TerminalSocket> viewers = new LinkedHashMap<>();
  private final ArrayBlockingQueue<Input> inputs = new ArrayBlockingQueue<>(128);
  private final SessionMapper metadata;
  private final Runnable onFinished;
  private String controller;
  private volatile String status = "ACTIVE";
  private Instant lastActivity = Instant.now();

  ManagedTerminal(String id, long owner, Pty pty, SessionMapper metadata, Runnable onFinished) {
    this.id = id;
    this.owner = owner;
    this.pty = pty;
    this.metadata = metadata;
    this.onFinished = onFinished;
  }

  long owner() {
    return owner;
  }

  boolean active() {
    return "ACTIVE".equals(status);
  }

  void start(ExecutorService readers, ExecutorService writers) {
    readers.execute(this::read);
    writers.execute(this::write);
  }

  synchronized void attach(TerminalSocket socket, long offset) {
    if (!active()) {
      throw new IllegalStateException("Terminal unavailable");
    }
    if (viewers.size() >= 8) {
      throw new IllegalStateException("Terminal viewer limit reached");
    }
    var replay = output.replay(offset);
    viewers.put(socket.id(), socket);
    lastActivity = Instant.now();
    if (controller == null) {
      controller = socket.id();
    }
    if (replay.truncated()) {
      socket.send(Map.of("type", "truncated", "offset", replay.start()));
    }
    for (int i = 0; i < replay.bytes().length; i += CHUNK_SIZE) {
      byte[] chunk =
          Arrays.copyOfRange(replay.bytes(), i, Math.min(i + CHUNK_SIZE, replay.bytes().length));
      socket.send(message(replay.start() + i, chunk));
    }
    sendControl(socket);
  }

  synchronized void takeControl(TerminalSocket socket) {
    if (active() && viewers.containsKey(socket.id()) && !socket.expired()) {
      controller = socket.id();
      lastActivity = Instant.now();
      viewers.values().forEach(this::sendControl);
    }
  }

  synchronized void detach(TerminalSocket socket) {
    if (viewers.remove(socket.id()) == null) {
      return;
    }
    if (socket.id().equals(controller)) {
      controller = null;
    }
    lastActivity = Instant.now();
    socket.close(CloseStatus.NORMAL);
  }

  synchronized void input(TerminalSocket socket, String data, int cols, int rows) {
    if (!active() || !socket.id().equals(controller) || socket.expired()) {
      return;
    }
    byte[] bytes = data == null ? null : data.getBytes(StandardCharsets.UTF_8);
    if (!inputs.offer(new Input(socket.id(), bytes, cols, rows))) {
      socket.send(Map.of("type", "notice", "message", "终端输入队列已满，请重试"));
    }
    lastActivity = Instant.now();
  }

  boolean expire(Duration idleTime) {
    synchronized (this) {
      for (var viewer : viewers.values().stream().filter(TerminalSocket::expired).toList()) {
        viewer.close(CloseStatus.POLICY_VIOLATION);
      }
      if (!active() || !viewers.isEmpty() || lastActivity.plus(idleTime).isAfter(Instant.now())) {
        return false;
      }
      status = "CLOSED";
    }
    finish();
    return true;
  }

  void close(String nextStatus) {
    synchronized (this) {
      if (!active()) {
        return;
      }
      status = nextStatus;
    }
    finish();
  }

  private void finish() {
    synchronized (this) {
      for (var socket : viewers.values()) {
        socket.send(Map.of("type", "ended", "status", status));
        // An ended message is queued before the normal closure.
        socket.send(CloseStatus.NORMAL);
      }
      viewers.clear();
      controller = null;
      inputs.clear();
      inputs.offer(new Input("", null, 0, 0));
    }
    try {
      pty.close();
    } finally {
      try {
        metadata.finish(id, status);
      } finally {
        onFinished.run();
      }
    }
  }

  private void read() {
    try {
      byte[] bytes = new byte[CHUNK_SIZE];
      var stream = pty.shell().getInputStream();
      for (int size; (size = stream.read(bytes)) != -1; ) {
        if (size != 0) {
          broadcast(bytes, size);
        }
      }
    } catch (IOException ignored) {
      // Losing SSH ends this terminal generation.
    } finally {
      close("DISCONNECTED");
    }
  }

  private synchronized void broadcast(byte[] bytes, int size) {
    if (!active()) {
      return;
    }
    long start = output.end();
    output.append(bytes, size);
    if (!viewers.isEmpty()) {
      var message = message(start, Arrays.copyOf(bytes, size));
      viewers.values().forEach(socket -> socket.send(message));
    }
  }

  private void write() {
    try {
      while (active()) {
        var input = inputs.take();
        synchronized (this) {
          var viewer = viewers.get(input.sender());
          if (!active()
              || viewer == null
              || viewer.expired()
              || !input.sender().equals(controller)) {
            continue;
          }
        }
        if (input.bytes() == null) {
          pty.shell().changeWindowDimensions(input.cols(), input.rows(), 0, 0);
          metadata.resize(id, input.cols(), input.rows());
        } else {
          var stream = pty.shell().getOutputStream();
          stream.write(input.bytes());
          stream.flush();
        }
      }
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      close("DISCONNECTED");
    } catch (IOException | RuntimeException error) {
      close("DISCONNECTED");
    }
  }

  private void sendControl(TerminalSocket socket) {
    socket.send(Map.of("type", "control", "controlling", socket.id().equals(controller)));
  }

  private static Map<String, Object> message(long start, byte[] bytes) {
    return Map.of(
        "type", "output", "offset", start, "data", Base64.getEncoder().encodeToString(bytes));
  }

  private record Input(String sender, byte[] bytes, int cols, int rows) {}
}
