package com.opspilot.host;

import com.opspilot.common.Api;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.*;
import org.springframework.stereotype.Service;

@Service
public class ProbeExecutor {
  public static final Map<String, String> COMMANDS =
      Map.of(
          "disk_usage", "LC_ALL=C df -Pk",
          "memory", "LC_ALL=C free -m",
          "load", "LC_ALL=C uptime",
          "processes", "LC_ALL=C ps -eo pid,pcpu,pmem,comm --sort=-pcpu | head -n 21");
  private final HostService hosts;
  private final SshConnector ssh;

  public ProbeExecutor(HostService hosts, SshConnector ssh) {
    this.hosts = hosts;
    this.ssh = ssh;
  }

  public String binding(long owner, long hostId) {
    var host = hosts.requireAgent(owner, hostId);
    return host.hostname
        + ":"
        + host.port
        + "/"
        + host.username
        + "/"
        + host.verifiedHostKey
        + "/"
        + host.secretIv;
  }

  public record ApprovalIdentity(String hostname, int port, String username, String fingerprint) {}

  public ApprovalIdentity approvalIdentity(long owner, long hostId) {
    var host = hosts.requireAgent(owner, hostId);
    return new ApprovalIdentity(host.hostname, host.port, host.username, host.verifiedHostKey);
  }

  public record Result(
      String status, String output, Integer exitCode, Instant sampledAt, boolean truncated) {}

  public Result execute(long owner, long hostId, String probe, String binding) {
    String command = COMMANDS.get(probe);
    if (command == null) throw Api.badInput("未知探针");
    var host = hosts.requireAgent(owner, hostId);
    if (!binding(owner, hostId).equals(binding)) throw Api.conflict("主机配置变化，请重新审批");
    try (var client = ssh.connect(host);
        var session = client.startSession()) {
      var readers = Executors.newVirtualThreadPerTaskExecutor();
      try {
        var execution = session.exec(command + " 2>&1");
        var output =
            readers.submit(
                () -> {
                  var stream = execution.getInputStream();
                  var retained = new java.io.ByteArrayOutputStream();
                  byte[] buffer = new byte[4096];
                  boolean truncated = false;
                  for (int count; (count = stream.read(buffer)) != -1; ) {
                    int available = Math.max(0, 32768 - retained.size());
                    retained.write(buffer, 0, Math.min(count, available));
                    truncated |= count > available;
                  }
                  return new Result(
                      "SUCCEEDED",
                      retained.toString(StandardCharsets.UTF_8),
                      execution.getExitStatus(),
                      Instant.now(),
                      truncated);
                });
        execution.join(10, TimeUnit.SECONDS);
        if (execution.getExitStatus() == null) {
          execution.close();
          output.cancel(true);
          return new Result("UNKNOWN", "", null, Instant.now(), false);
        }
        var result = output.get(2, TimeUnit.SECONDS);
        return new Result(
            execution.getExitStatus() == 0 ? "SUCCEEDED" : "FAILED",
            result.output(),
            execution.getExitStatus(),
            result.sampledAt(),
            result.truncated());
      } finally {
        readers.shutdownNow();
      }
    } catch (Exception error) {
      if (error instanceof InterruptedException) Thread.currentThread().interrupt();
      return new Result("UNKNOWN", "", null, Instant.now(), false);
    }
  }
}
