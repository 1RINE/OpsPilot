package com.opspilot.host;

import com.opspilot.auth.AuthController;
import com.opspilot.common.Api;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.Callable;
import net.schmizz.sshj.sftp.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/hosts/{id}/files")
public class RemoteFiles {
  private static final int LIMIT = 2 * 1024 * 1024;
  private final HostService hosts;
  private final SshConnector ssh;
  private final Object[] locks =
      java.util.stream.IntStream.range(0, 256).mapToObj(index -> new Object()).toArray();

  public RemoteFiles(HostService hosts, SshConnector ssh) {
    this.hosts = hosts;
    this.ssh = ssh;
  }

  record Entry(String name, boolean directory, long size) {}

  public record Content(String path, String content, String digest) {}

  public record Write(
      @NotBlank String path,
      @NotNull @Size(max = 2097152) String content,
      @NotBlank String expectedDigest) {}

  @GetMapping("/list")
  Callable<Api.Response<List<Entry>>> list(
      @AuthenticationPrincipal Jwt jwt,
      @PathVariable long id,
      @RequestParam(defaultValue = "/") String path) {
    return () -> {
      validate(path);
      try (var client = ssh.connect(hosts.require(AuthController.owner(jwt), id));
          var sftp = client.newSFTPClient()) {
        var entries =
            sftp.ls(path).stream()
                .filter(item -> !Set.of(".", "..").contains(item.getName()))
                .map(
                    item ->
                        new Entry(
                            item.getName(), item.isDirectory(), item.getAttributes().getSize()))
                .sorted(
                    Comparator.comparing(Entry::directory).reversed().thenComparing(Entry::name))
                .toList();
        return new Api.Response<>(entries);
      }
    };
  }

  @GetMapping
  Callable<Api.Response<Content>> read(
      @AuthenticationPrincipal Jwt jwt, @PathVariable long id, @RequestParam String path) {
    return () -> new Api.Response<>(readContent(AuthController.owner(jwt), id, path));
  }

  public Content readContent(long owner, long id, String path) throws Exception {
    return readContent(owner, id, path, null);
  }

  public Content readContent(long owner, long id, String path, String binding) throws Exception {
    validate(path);
    try (var client = ssh.connect(hosts.requireBound(owner, id, binding));
        var sftp = client.newSFTPClient()) {
      return content(sftp, path);
    }
  }

  @PutMapping
  Callable<Api.Response<Content>> write(
      @AuthenticationPrincipal Jwt jwt, @PathVariable long id, @Valid @RequestBody Write input) {
    return () -> new Api.Response<>(writeContent(AuthController.owner(jwt), id, input));
  }

  public Content writeContent(long owner, long id, Write input) throws Exception {
    return writeContent(owner, id, input, null);
  }

  public Content writeContent(long owner, long id, Write input, String binding) throws Exception {

    validate(input.path());
    // Serializes writes from this backend. External writers are checked immediately before rename.
    Object lock = locks[Math.floorMod((id + ":" + input.path()).hashCode(), locks.length)];
    synchronized (lock) {
      try (var client = ssh.connect(hosts.requireBound(owner, id, binding));
          var sftp = client.newSFTPClient()) {
        String path = input.path();
        var original = content(sftp, path);
        if (!original.digest().equals(input.expectedDigest()))
          throw Api.conflict("文件已变化，请重新读取和审阅 Diff");
        byte[] bytes = input.content().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > LIMIT || input.content().indexOf(0) >= 0)
          throw Api.badInput("文件过大或包含二进制内容");
        var attributes = sftp.stat(path);
        String temporary = path + ".opspilot-" + UUID.randomUUID();
        try {
          try (var file =
              sftp.open(temporary, EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL))) {
            for (int offset = 0; offset < bytes.length; offset += 16384) {
              file.write(offset, bytes, offset, Math.min(16384, bytes.length - offset));
            }
            file.setAttributes(
                new FileAttributes.Builder()
                    .withPermissions(attributes.getPermissions())
                    .withUIDGID(attributes.getUID(), attributes.getGID())
                    .build());
          }
          if (!content(sftp, path).digest().equals(input.expectedDigest()))
            throw Api.conflict("文件在保存期间发生变化");
          sftp.rename(temporary, path, EnumSet.of(RenameFlags.ATOMIC, RenameFlags.OVERWRITE));
          return new Content(path, input.content(), digest(bytes));
        } finally {
          if (sftp.statExistence(temporary) != null) sftp.rm(temporary);
        }
      }
    }
  }

  private static Content content(SFTPClient sftp, String path) throws Exception {
    String canonical = sftp.canonicalize(path);
    if ((path.startsWith("/etc/nginx/") || path.startsWith("/var/log/nginx/"))
        && !canonical.equals(path)) {
      throw Api.badInput("受控目录内的文件路径不可经过符号链接");
    }
    var attributes = sftp.lstat(path);
    if (attributes.getType() != FileMode.Type.REGULAR || attributes.getSize() > LIMIT) {
      throw Api.badInput("仅支持 2 MiB 以内的普通文本文件");
    }
    try (var file = sftp.open(path, EnumSet.of(OpenMode.READ))) {
      var out = new java.io.ByteArrayOutputStream();
      byte[] buffer = new byte[16384];
      for (int count; (count = file.read(out.size(), buffer, 0, buffer.length)) > 0; ) {
        if (out.size() + count > LIMIT) throw Api.badInput("文件超过大小限制");
        out.write(buffer, 0, count);
      }
      byte[] bytes = out.toByteArray();
      String text;
      try {
        text =
            StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
      } catch (java.nio.charset.CharacterCodingException error) {
        throw Api.badInput("文件不是 UTF-8 文本");
      }
      if (text.indexOf(0) >= 0) throw Api.badInput("无法编辑二进制文件");
      return new Content(path, text, digest(bytes));
    }
  }

  private static String digest(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  private static void validate(String path) {
    if (path == null
        || !path.startsWith("/")
        || path.length() > 4096
        || path.chars().anyMatch(Character::isISOControl)) {
      throw Api.badInput("请输入绝对路径");
    }
  }
}
