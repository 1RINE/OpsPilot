package com.opspilot.host;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.connection.channel.direct.Session;
import org.junit.jupiter.api.*;

class ProbeExecutorTest {
  HostService hosts;
  SshConnector connector;
  Session.Command command;
  ProbeExecutor probes;
  String binding;

  @BeforeEach
  void setup() throws Exception {
    hosts = mock(HostService.class);
    connector = mock(SshConnector.class);
    var host = new SshHost();
    host.id = 1L;
    host.hostname = "fixture";
    host.port = 22;
    host.username = "ops";
    host.verifiedHostKey = "key";
    host.secretIv = "iv";
    when(hosts.requireAgent(1, 1)).thenReturn(host);
    var client = mock(SSHClient.class);
    var session = mock(Session.class);
    command = mock(Session.Command.class);
    when(connector.connect(host)).thenReturn(client);
    when(client.startSession()).thenReturn(session);
    when(session.exec(anyString())).thenReturn(command);
    probes = new ProbeExecutor(hosts, connector);
    binding = probes.binding(1, 1);
  }

  @Test
  void retainsChunkedUtf8OutputAndNonzeroExit() throws Exception {
    byte[] bytes = "测试输出\n".repeat(50).getBytes(StandardCharsets.UTF_8);
    when(command.getInputStream())
        .thenReturn(
            new ByteArrayInputStream(bytes) {
              @Override
              public synchronized int read(byte[] target, int offset, int count) {
                return super.read(target, offset, Math.min(7, count));
              }
            });
    when(command.getExitStatus()).thenReturn(2);
    var result = probes.execute(1, 1, "memory", binding);
    assertThat(result.status()).isEqualTo("FAILED");
    assertThat(result.exitCode()).isEqualTo(2);
    assertThat(result.output()).isEqualTo(new String(bytes, StandardCharsets.UTF_8));
  }

  @Test
  void drainsOversizedOutputWithoutGrowingRetainedMemory() throws Exception {
    when(command.getInputStream()).thenReturn(new ByteArrayInputStream(new byte[200000]));
    when(command.getExitStatus()).thenReturn(0);
    var result = probes.execute(1, 1, "load", binding);
    assertThat(result.status()).isEqualTo("SUCCEEDED");
    assertThat(result.output()).hasSize(32768);
    assertThat(result.truncated()).isTrue();
  }

  @Test
  void missingExitOrInterruptedWaitIsUnknown() throws Exception {
    when(command.getInputStream()).thenReturn(new ByteArrayInputStream(new byte[0]));
    when(command.getExitStatus()).thenReturn(null);
    assertThat(probes.execute(1, 1, "load", binding).status()).isEqualTo("UNKNOWN");
    when(command.getExitStatus()).thenReturn(0);
    Thread.currentThread().interrupt();
    try {
      assertThat(probes.execute(1, 1, "load", binding).status()).isEqualTo("UNKNOWN");
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void lostOutputStreamIsUnknown() throws Exception {
    when(command.getInputStream())
        .thenReturn(
            new InputStream() {
              @Override
              public int read() throws IOException {
                throw new IOException("fixture disconnect");
              }
            });
    when(command.getExitStatus()).thenReturn(0);
    assertThat(probes.execute(1, 1, "load", binding).status()).isEqualTo("UNKNOWN");
  }
}
