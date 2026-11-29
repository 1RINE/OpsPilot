package com.opspilot.host;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.auth.AesGcmCryptoService;
import com.opspilot.common.Api;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class HostService {
  private final HostMapper hosts;
  private final AesGcmCryptoService crypto;
  private final ObjectMapper json;

  public HostService(HostMapper hosts, AesGcmCryptoService crypto, ObjectMapper json) {
    this.hosts = hosts;
    this.crypto = crypto;
    this.json = json;
  }

  public record HostInput(
      @NotBlank @Size(max = 100) String name,
      @NotBlank @Size(max = 253) @Pattern(regexp = "[A-Za-z0-9._:%-]+") String hostname,
      @Min(1) @Max(65535) int port,
      @NotBlank @Size(max = 100) @Pattern(regexp = "[^\\p{Cntrl}]+") String username,
      @NotNull SshHost.AuthType authType,
      @NotBlank @Pattern(regexp = "SHA256:[A-Za-z0-9+/]{43}=?") String verifiedHostKey,
      @Size(max = 65536) String secret,
      @Size(max = 4096) String passphrase,
      @Min(0) Long agentHostId) {
    public HostInput(
        String name,
        String hostname,
        int port,
        String username,
        SshHost.AuthType authType,
        String verifiedHostKey,
        String secret,
        String passphrase) {
      this(name, hostname, port, username, authType, verifiedHostKey, secret, passphrase, null);
    }
  }

  public record HostView(
      long id,
      String name,
      String hostname,
      int port,
      String username,
      SshHost.AuthType authType,
      String verifiedHostKey,
      Instant lastSeenAt,
      HostTelemetry.Snapshot snapshot,
      Long agentHostId) {}

  record Connection(
      String hostname,
      int port,
      String username,
      String fingerprint,
      SshHost.AuthType authType,
      String secret,
      String passphrase) {}

  public List<HostView> list(long owner) {
    return hosts
        .selectList(new QueryWrapper<SshHost>().eq("user_id", owner).orderByAsc("name", "id"))
        .stream()
        .map(this::view)
        .toList();
  }

  public HostView create(long owner, HostInput input) {
    SshHost host = new SshHost();
    host.userId = owner;
    apply(host, input);
    applyAgentLink(host, input);
    hosts.insert(host);
    return view(host);
  }

  @Transactional
  public HostView update(long owner, long id, HostInput input) {
    SshHost host = lock(owner, id);
    String previousIv = host.secretIv;
    apply(host, input);
    applyAgentLink(host, input);
    if (!previousIv.equals(host.secretIv)) {
      requireNoActiveSessions(id);
      host.lastSeenAt = null;
      host.osInfoJson = null;
    }
    hosts.replace(host);
    return view(host);
  }

  @Transactional
  public void delete(long owner, long id) {
    lock(owner, id);
    requireNoActiveSessions(id);
    if (hosts.agentReferences(id) > 0) throw Api.conflict("请先解除其他主机对此 Agent 账号的关联");
    hosts.deleteById(id);
  }

  public SshHost require(long owner, long id) {
    return found(hosts.find(owner, id));
  }

  public SshHost lock(long owner, long id) {
    return found(hosts.lock(owner, id));
  }

  private SshHost found(SshHost host) {
    if (host == null) {
      throw Api.missing("主机不存在");
    }
    return host;
  }

  private void requireNoActiveSessions(long id) {
    if (hosts.activeSessions(id) != 0) {
      throw Api.conflict("请先关闭此主机的活动 SSH 会话");
    }
  }

  public HostTelemetry.Snapshot cachedSnapshot(long owner, long id) {
    return view(require(owner, id)).snapshot();
  }

  public String identity(SshHost host) {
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

  public SshHost requireBound(long owner, long id, String binding) {
    SshHost host = binding == null ? require(owner, id) : requireAgent(owner, id);
    if (binding != null && !identity(host).equals(binding)) throw Api.conflict("主机配置变化，请重新审批");
    return host;
  }

  public SshHost requireAgent(long owner, long hostId) {
    SshHost target = require(owner, hostId);
    if (target.agentHostId == null) throw Api.conflict("请在主机编辑中关联独立的 Agent SSH 账号");
    SshHost agent = require(owner, target.agentHostId);
    validateAgentLink(target, agent);
    return agent;
  }

  private void applyAgentLink(SshHost target, HostInput input) {
    if (input.agentHostId() != null)
      target.agentHostId = input.agentHostId() == 0 ? null : input.agentHostId();
    if (target.agentHostId != null)
      validateAgentLink(target, require(target.userId, target.agentHostId));
  }

  private void validateAgentLink(SshHost target, SshHost agent) {
    if (target.username.equals(agent.username)
        || agent.username.equals("root")
        || !target.hostname.equals(agent.hostname)
        || target.port != agent.port
        || !target.verifiedHostKey.equals(agent.verifiedHostKey))
      throw Api.badInput("Agent 账号必须是同一主机上独立的非 root SSH 账号");
  }

  public void requireSameConnection(SshHost previous, SshHost current) {
    if (!previous.secretIv.equals(current.secretIv)) {
      throw Api.conflict("主机配置已更新，请重试");
    }
  }

  public void recordConnection(SshHost host) {
    requireUnchanged(hosts.recordConnection(host.userId, host.id, host.secretIv));
  }

  void recordSnapshot(SshHost host, HostTelemetry.Snapshot snapshot) {
    try {
      requireUnchanged(
          hosts.recordSnapshot(
              host.userId, host.id, host.secretIv, json.writeValueAsString(snapshot)));
    } catch (JsonProcessingException error) {
      throw new IllegalStateException("Could not encode telemetry", error);
    }
  }

  private void requireUnchanged(int affected) {
    if (affected == 0) {
      throw Api.conflict("主机配置已更新，请重试");
    }
  }

  Connection connection(SshHost host) {
    String binding = binding(host);
    String secret = crypto.decrypt(host.encryptedSecret, host.secretIv, binding + "\nsecret");
    String passphrase =
        host.encryptedPassphrase == null
            ? null
            : crypto.decrypt(host.encryptedPassphrase, host.passphraseIv, binding + "\npassphrase");
    return new Connection(
        host.hostname,
        host.port,
        host.username,
        host.verifiedHostKey,
        host.authType,
        secret,
        passphrase);
  }

  private void apply(SshHost host, HostInput input) {
    String previousBinding = binding(host);
    host.name = input.name().strip();
    host.hostname = input.hostname();
    host.port = input.port();
    host.username = input.username();
    host.authType = input.authType();
    host.verifiedHostKey = input.verifiedHostKey().replace("=", "");
    String nextBinding = binding(host);

    if (input.secret() == null || input.secret().isEmpty()) {
      if (host.encryptedSecret == null
          || !previousBinding.equals(nextBinding)
          || input.passphrase() != null) {
        throw Api.badInput("新增主机或修改连接信息时，请重新填写 SSH 凭据");
      }
      return;
    }
    if (host.authType == SshHost.AuthType.PASSWORD && input.passphrase() != null) {
      throw Api.badInput("密码登录无需私钥口令");
    }
    var encrypted = crypto.encrypt(input.secret(), nextBinding + "\nsecret");
    host.encryptedSecret = encrypted.ciphertext();
    host.secretIv = encrypted.iv();
    host.encryptedPassphrase = null;
    host.passphraseIv = null;
    if (input.passphrase() != null && !input.passphrase().isEmpty()) {
      var passphrase = crypto.encrypt(input.passphrase(), nextBinding + "\npassphrase");
      host.encryptedPassphrase = passphrase.ciphertext();
      host.passphraseIv = passphrase.iv();
    }
  }

  private String binding(SshHost host) {
    return host.userId
        + "\n"
        + host.hostname
        + "\n"
        + host.port
        + "\n"
        + host.username
        + "\n"
        + host.authType
        + "\n"
        + host.verifiedHostKey;
  }

  private HostView view(SshHost host) {
    try {
      var snapshot =
          host.osInfoJson == null
              ? null
              : json.readValue(host.osInfoJson, HostTelemetry.Snapshot.class);
      return new HostView(
          host.id,
          host.name,
          host.hostname,
          host.port,
          host.username,
          host.authType,
          host.verifiedHostKey,
          host.lastSeenAt,
          snapshot,
          host.agentHostId);
    } catch (JsonProcessingException error) {
      throw new IllegalStateException("Could not decode telemetry", error);
    }
  }
}
