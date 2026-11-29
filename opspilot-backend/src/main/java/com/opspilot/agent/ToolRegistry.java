package com.opspilot.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.opspilot.common.Api;
import com.opspilot.host.AgentFileTools;
import com.opspilot.host.ProbeExecutor;
import java.util.*;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;

@Component
public class ToolRegistry {
  public static final String VERSION = "1";

  public record AgentTool(String name, String description, String schema, boolean remote) {}

  public static final List<AgentTool> TOOLS =
      List.of(
          new AgentTool(
              "run_probe",
              "申请执行只读 Linux 诊断探针（需人工审批）",
              """
          {"type":"object","properties":{"probeId":{"type":"string","enum":["disk_usage","memory","load","processes"]}},"required":["probeId"],"additionalProperties":false}
          """,
              true),
          new AgentTool(
              "read_remote_file",
              "读取允许范围内的 nginx 配置或日志文件（需人工审批）",
              """
          {"type":"object","properties":{"path":{"type":"string"},"startLine":{"type":"integer","minimum":1},"endLine":{"type":"integer","minimum":1}},"required":["path"],"additionalProperties":false}
          """,
              true),
          new AgentTool(
              "write_remote_file",
              "基于原文件摘要写入已审阅的 nginx 配置文件（需人工审批）",
              """
          {"type":"object","properties":{"path":{"type":"string"},"content":{"type":"string"},"expectedDigest":{"type":"string"}},"required":["path","content","expectedDigest"],"additionalProperties":false}
          """,
              true),
          new AgentTool(
              "finish_task",
              "引用成功工具证据编号并输出最终中文诊断结论",
              """
          {"type":"object","properties":{"text":{"type":"string"},"evidenceSeq":{"type":"integer","minimum":1}},"required":["text","evidenceSeq"],"additionalProperties":false}
          """,
              false),
          new AgentTool(
              "get_host_snapshot",
              "读取已缓存的主机指标快照及采样时间（仅在确实需要排查主机数据时调用）",
              """
          {"type":"object","properties":{},"required":[],"additionalProperties":false}
          """,
              false),
          new AgentTool(
              "ask_user",
              "向用户回复说明、回答常识问题或追问排查所需信息",
              """
          {"type":"object","properties":{"text":{"type":"string"}},"required":["text"],"additionalProperties":false}
          """,
              false));
  private final AgentStore store;
  private final AgentFileTools files;

  ToolRegistry(AgentStore store, AgentFileTools files) {
    this.store = store;
    this.files = files;
  }

  public AgentTool require(String name) {
    return TOOLS.stream()
        .filter(tool -> tool.name().equals(name))
        .findFirst()
        .orElseThrow(() -> Api.badInput("未知工具"));
  }

  JsonNode validate(String name, String arguments) {
    AgentTool tool = require(name);
    JsonNode schema = store.payload(tool.schema()), args = store.payload(arguments);
    if (!args.isObject()) throw Api.badInput("工具参数必须为对象");
    for (var required : schema.path("required")) {
      if (!args.hasNonNull(required.asText())) throw Api.badInput("工具缺少必要参数");
    }
    args.fieldNames()
        .forEachRemaining(
            field -> {
              JsonNode fieldSchema = schema.path("properties").path(field);
              JsonNode value = args.path(field);
              if (fieldSchema.isMissingNode()) throw Api.badInput("工具包含未知参数");
              String type = fieldSchema.path("type").asText();
              if ((type.equals("string") && !value.isTextual())
                  || (type.equals("integer") && !value.isIntegralNumber()))
                throw Api.badInput("工具参数类型无效");
              if (fieldSchema.has("minimum")
                  && value.longValue() < fieldSchema.path("minimum").longValue())
                throw Api.badInput("工具参数超出范围");
            });
    if (name.equals("run_probe")
        && !ProbeExecutor.COMMANDS.containsKey(args.path("probeId").asText()))
      throw Api.badInput("未知探针");
    if (AgentFileTools.supported(name)) files.validate(name, arguments);
    if (Set.of("ask_user", "finish_task").contains(name) && args.path("text").asText().isBlank())
      throw Api.badInput("工具说明不可为空");
    return args;
  }

  static ToolCallback[] callbacks(JsonNode snapshot) {
    var tools = new ArrayList<AgentTool>();
    if (snapshot.isArray()) {
      for (var saved : snapshot) {
        String name = saved.path("name").asText();
        if (TOOLS.stream().anyMatch(current -> current.name().equals(name))) {
          tools.add(
              new AgentTool(
                  name,
                  saved.path("description").asText(),
                  saved.path("schema").asText(),
                  saved.path("remote").asBoolean()));
        }
      }
    } else tools.addAll(TOOLS);
    return tools.stream()
        .map(
            tool ->
                new ToolCallback() {
                  public ToolDefinition getToolDefinition() {
                    return ToolDefinition.builder()
                        .name(tool.name())
                        .description(tool.description())
                        .inputSchema(tool.schema())
                        .build();
                  }

                  public String call(String input) {
                    throw new IllegalStateException("Server approval is required");
                  }
                })
        .toArray(ToolCallback[]::new);
  }
}
