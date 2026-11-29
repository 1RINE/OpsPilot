package com.opspilot.host;

import com.opspilot.common.Api;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class HostTelemetry {
  private static final String SCRIPT =
      """
            export LC_ALL=C
            exec 2>/dev/null
            printf 'os='; uname -srm
            printf 'uptime='; cut -d' ' -f1 /proc/uptime
            printf 'cores='; nproc
            printf 'load='; cut -d' ' -f1-3 /proc/loadavg
            printf 'memory='; free -m | awk '/^Mem:/ {print $2, $7}'
            printf 'disk='; df -Pk / | awk 'NR == 2 { print $2, $3, $5 }'
            cpu() { awk '/^cpu / {print $2+$3+$4+$5+$6+$7+$8+$9, $5+$6}' /proc/stat; }
            printf 'cpuBefore='; cpu
            sleep 1
            printf 'cpuAfter='; cpu
            """;

  private final HostService hosts;
  private final SshConnector ssh;

  public HostTelemetry(HostService hosts, SshConnector ssh) {
    this.hosts = hosts;
    this.ssh = ssh;
  }

  public record Snapshot(
      Instant sampledAt,
      String os,
      long uptimeSeconds,
      int cores,
      String load,
      long memoryTotalMiB,
      long memoryAvailableMiB,
      int cpuPercent,
      long diskTotalKiB,
      long diskUsedKiB,
      int diskPercent) {}

  public void check(long owner, long id) {
    var host = hosts.require(owner, id);
    try (var client = ssh.connect(host)) {
      hosts.recordConnection(host);
    } catch (IOException error) {
      throw unavailable();
    }
  }

  public Snapshot collect(long owner, long id) {
    var host = hosts.require(owner, id);
    try (var client = ssh.connect(host);
        var session = client.startSession()) {
      var command = session.exec(SCRIPT);
      command.join(6, TimeUnit.SECONDS);
      if (!Integer.valueOf(0).equals(command.getExitStatus())) {
        throw unavailable();
      }
      byte[] output = command.getInputStream().readNBytes(8193);
      if (output.length > 8192) {
        throw unavailable();
      }
      var snapshot = parse(new String(output, StandardCharsets.UTF_8));
      hosts.recordSnapshot(host, snapshot);
      return snapshot;
    } catch (IOException | IllegalArgumentException error) {
      throw unavailable();
    }
  }

  static Snapshot parse(String output) {
    var fields = new HashMap<String, String>();
    for (String line : output.lines().toList()) {
      int separator = line.indexOf('=');
      if (separator > 0) {
        fields.put(line.substring(0, separator), line.substring(separator + 1).strip());
      }
    }
    String[] memory = parts(fields.get("memory"), 2);
    String[] disk = parts(fields.get("disk"), 3);
    String[] before = parts(fields.get("cpuBefore"), 2);
    String[] after = parts(fields.get("cpuAfter"), 2);
    long totalTicks = Long.parseLong(after[0]) - Long.parseLong(before[0]);
    long idleTicks = Long.parseLong(after[1]) - Long.parseLong(before[1]);
    if (totalTicks <= 0 || idleTicks < 0 || idleTicks > totalTicks) {
      throw new IllegalArgumentException("Invalid CPU sample");
    }
    int cpu = (int) Math.round(100.0 * (totalTicks - idleTicks) / totalTicks);
    String os = fields.get("os");
    if (os == null || os.isBlank()) {
      throw new IllegalArgumentException("Missing operating system");
    }
    return new Snapshot(
        Instant.now(),
        os,
        (long) Double.parseDouble(parts(fields.get("uptime"), 1)[0]),
        Integer.parseInt(parts(fields.get("cores"), 1)[0]),
        String.join(" ", parts(fields.get("load"), 3)),
        Long.parseLong(memory[0]),
        Long.parseLong(memory[1]),
        cpu,
        Long.parseLong(disk[0]),
        Long.parseLong(disk[1]),
        Integer.parseInt(disk[2].replace("%", "")));
  }

  private static String[] parts(String field, int required) {
    if (field == null || field.isBlank()) {
      throw new IllegalArgumentException("Missing telemetry field");
    }
    String[] words = field.split("\\s+");
    if (words.length < required) {
      throw new IllegalArgumentException("Incomplete telemetry field");
    }
    return words;
  }

  private static Api.Problem unavailable() {
    return new Api.Problem(HttpStatus.BAD_GATEWAY, "TELEMETRY_UNAVAILABLE", "无法采集 Linux 主机指标");
  }
}
