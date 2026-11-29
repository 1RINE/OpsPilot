package com.opspilot.host;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.Api;
import java.time.Instant;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class AgentFileTools {
  private final RemoteFiles files;
  private final ObjectMapper json;

  public AgentFileTools(RemoteFiles files, ObjectMapper json) {
    this.files = files;
    this.json = json;
  }

  public static boolean supported(String name) {
    return name.equals("read_remote_file") || name.equals("write_remote_file");
  }

  public void validate(String name, String arguments) {
    try {
      var args = json.readTree(arguments);
      String path = args.path("path").asText();
      var normalized = java.nio.file.Path.of(path).normalize();
      if (!normalized.isAbsolute()
          || !normalized.toString().equals(path)
          || !(path.startsWith("/etc/nginx/") || path.startsWith("/var/log/nginx/"))) {
        throw Api.badInput("Agent 文件工具仅允许 /etc/nginx/ 和 /var/log/nginx/ 内的规范路径");
      }
      if (path.toLowerCase().matches(".*(?:secret|credential|password|private|\\.key).*")) {
        throw Api.badInput("Agent 禁止访问敏感凭据路径");
      }
      int start = args.path("startLine").asInt(1), end = args.path("endLine").asInt(start + 199);
      if (name.equals("read_remote_file") && (start < 1 || end < start || end - start > 1999))
        throw Api.badInput("读取行范围无效，单次最多 2000 行");
      if (name.equals("write_remote_file")
          && (!args.path("content").isTextual()
              || args.path("content").asText().length() > 65536
              || !args.path("expectedDigest").asText().matches("[0-9a-f]{64}"))) {
        throw Api.badInput("写文件需要明确内容与原文件摘要");
      }
    } catch (java.io.IOException error) {
      throw Api.badInput("文件参数无效");
    }
  }

  public Object execute(long owner, long host, String name, String arguments, String binding) {
    try {
      validate(name, arguments);
      var args = json.readTree(arguments);
      String path = args.path("path").asText();
      var result =
          name.equals("read_remote_file")
              ? files.readContent(owner, host, path, binding)
              : files.writeContent(
                  owner,
                  host,
                  new RemoteFiles.Write(
                      path, args.path("content").asText(), args.path("expectedDigest").asText()),
                  binding);
      String text = result.content();
      int start = args.path("startLine").asInt(1), end = args.path("endLine").asInt(start + 199);
      if (name.equals("read_remote_file"))
        text =
            text.lines()
                .skip(start - 1L)
                .limit(end - start + 1L)
                .collect(java.util.stream.Collectors.joining("\n"));
      // Avoid persisting secrets that appear in otherwise permitted configuration files.
      text =
          text.replaceAll(
              "(?im)(password|token|secret|api[_-]?key)\\s*[:=]\\s*[^\\s;]+", "$1=[REDACTED]");
      return Map.of(
          "status",
          "SUCCEEDED",
          "path",
          result.path(),
          "digest",
          result.digest(),
          "content",
          text.substring(0, Math.min(text.length(), 16000)),
          "sampledAt",
          Instant.now().toString());
    } catch (Api.Problem error) {
      return Map.of(
          "status",
          "FAILED",
          "reason",
          "VALIDATION_FAILED",
          "message",
          error.getMessage(),
          "sampledAt",
          Instant.now().toString());
    } catch (Exception error) {
      return Map.of(
          "status",
          name.equals("write_remote_file") ? "UNKNOWN" : "FAILED",
          "message",
          "文件操作未获得可信结果，请核对文件",
          "sampledAt",
          Instant.now().toString());
    }
  }
}
