package com.opspilot.host;

import com.opspilot.common.Api;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import net.schmizz.sshj.DefaultConfig;
import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.connection.channel.direct.Session;
import net.schmizz.sshj.transport.verification.FingerprintVerifier;
import net.schmizz.sshj.transport.verification.HostKeyVerifier;
import net.schmizz.sshj.userauth.password.PasswordUtils;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class SshConnector {
  private final HostService hosts;

  public SshConnector(HostService hosts) {
    this.hosts = hosts;
  }

  public SSHClient connect(SshHost host) {
    var settings = hosts.connection(host);
    var client = new SSHClient(new DefaultConfig());
    var verifier = FingerprintVerifier.getInstance(settings.fingerprint());
    var mismatched = new AtomicBoolean();
    client.addHostKeyVerifier(
        new HostKeyVerifier() {
          @Override
          public boolean verify(String hostname, int port, java.security.PublicKey key) {
            boolean valid = verifier.verify(hostname, port, key);
            mismatched.set(!valid);
            return valid;
          }

          @Override
          public java.util.List<String> findExistingAlgorithms(String hostname, int port) {
            return verifier.findExistingAlgorithms(hostname, port);
          }
        });
    client.setConnectTimeout(5000);
    client.setTimeout(7000);
    try {
      client.connect(settings.hostname(), settings.port());
      switch (settings.authType()) {
        case PASSWORD -> client.authPassword(settings.username(), settings.secret());
        case PRIVATE_KEY -> {
          var passphrase =
              settings.passphrase() == null
                  ? null
                  : PasswordUtils.createOneOff(settings.passphrase().toCharArray());
          client.authPublickey(
              settings.username(), client.loadKeys(settings.secret(), null, passphrase));
        }
      }
      client.getConnection().getKeepAlive().setKeepAliveInterval(20);
      return client;
    } catch (IOException | RuntimeException error) {
      close(client);
      String message = mismatched.get() ? "SSH 主机指纹不匹配，已阻止连接" : "SSH 连接失败，请检查主机地址和凭据";
      throw new Api.Problem(HttpStatus.BAD_GATEWAY, "SSH_CONNECTION_FAILED", message);
    }
  }

  public record Pty(SSHClient client, Session.Shell shell) implements AutoCloseable {
    @Override
    public void close() {
      SshConnector.close(client);
    }
  }

  public Pty openTerminal(SshHost host, int cols, int rows) {
    var client = connect(host);
    try {
      var session = client.startSession();
      session.allocatePTY("xterm-256color", cols, rows, 0, 0, java.util.Map.of());
      var shell = session.startShell();
      client.getSocket().setSoTimeout(0);
      return new Pty(client, shell);
    } catch (IOException | RuntimeException error) {
      close(client);
      throw new Api.Problem(HttpStatus.BAD_GATEWAY, "PTY_FAILED", "无法启动 SSH 终端");
    }
  }

  private static void close(SSHClient client) {
    try {
      client.close();
    } catch (IOException ignored) {
      // The connection may already be closed.
    }
  }
}
