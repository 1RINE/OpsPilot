package com.opspilot.ssh;

import com.opspilot.common.Api;
import com.opspilot.host.HostService;
import com.opspilot.host.SshConnector;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class SshSessions {
  private final Map<String, ManagedTerminal> active = new ConcurrentHashMap<>();
  private final Semaphore capacity = new Semaphore(24);
  private final SessionMapper metadata;
  private final HostService hosts;
  private final SshConnector connector;
  private final TransactionTemplate transactions;
  private final Duration idleTime;
  private final java.util.concurrent.ExecutorService readers =
      Executors.newThreadPerTaskExecutor(
          Thread.ofVirtual().name("ssh-stream-reader-", 0).factory());
  private final java.util.concurrent.ExecutorService writers =
      Executors.newThreadPerTaskExecutor(
          Thread.ofVirtual().name("ssh-stream-writer-", 0).factory());

  SshSessions(
      SessionMapper metadata,
      HostService hosts,
      SshConnector connector,
      TransactionTemplate transactions,
      @Value("${opspilot.terminal-idle-minutes}") long idleMinutes) {
    this.metadata = metadata;
    this.hosts = hosts;
    this.connector = connector;
    this.transactions = transactions;
    idleTime = Duration.ofMinutes(idleMinutes);
  }

  @EventListener(ApplicationReadyEvent.class)
  void recover() {
    metadata.disconnectOld();
  }

  SessionMapper.Info start(long owner, long hostId, int cols, int rows) {
    if (!capacity.tryAcquire()) {
      throw new Api.Problem(HttpStatus.TOO_MANY_REQUESTS, "TERMINAL_LIMIT", "活动终端已达上限");
    }
    String id = UUID.randomUUID().toString();
    SshConnector.Pty pty = null;
    boolean registered = false;
    try {
      var host = hosts.require(owner, hostId);
      pty = connector.openTerminal(host, cols, rows);
      var info =
          transactions.execute(
              transaction -> {
                var locked = hosts.lock(owner, hostId);
                hosts.requireSameConnection(host, locked);
                metadata.create(id, owner, hostId, locked.name(), cols, rows);
                hosts.recordConnection(locked);
                return metadata.find(owner, id);
              });
      var terminal =
          new ManagedTerminal(
              id,
              owner,
              pty,
              metadata,
              () -> {
                active.remove(id);
                capacity.release();
              });
      active.put(id, terminal);
      registered = true;
      try {
        terminal.start(readers, writers);
      } catch (RuntimeException error) {
        terminal.close("DISCONNECTED");
        throw error;
      }
      return info;
    } finally {
      if (!registered) {
        if (pty != null) {
          pty.close();
        }
        capacity.release();
      }
    }
  }

  List<SessionMapper.Info> list(long owner) {
    return metadata.list(owner);
  }

  public void requireActive(long owner, String id) {
    getActive(owner, id);
  }

  ManagedTerminal getActive(long owner, String id) {
    var terminal = active.get(id);
    if (terminal == null || terminal.owner() != owner || !terminal.active()) {
      throw Api.missing("活动 SSH 会话不存在");
    }
    return terminal;
  }

  void close(long owner, String id) {
    var terminal = active.get(id);
    if (terminal != null && terminal.owner() == owner) {
      terminal.close("CLOSED");
    } else if (metadata.find(owner, id) == null) {
      throw Api.missing("SSH 会话不存在");
    }
  }

  @Scheduled(fixedDelay = 30000)
  void scheduleIdleCleanup() {
    for (var terminal : active.values()) {
      if (terminal.active()) {
        writers.execute(() -> terminal.expire(idleTime));
      }
    }
  }

  @PreDestroy
  void shutdown() {
    for (var terminal : active.values()) {
      terminal.close("DISCONNECTED");
    }
    readers.shutdownNow();
    writers.shutdownNow();
  }
}
