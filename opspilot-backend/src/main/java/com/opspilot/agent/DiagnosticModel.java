package com.opspilot.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.opspilot.auth.LlmSettingsService;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.anthropic.api.AnthropicApi;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.stereotype.Component;

@Component
public class DiagnosticModel {
  private record ClientPair(
      String baseUrl, String apiKey, String defaultName, AnthropicChatModel summary) {}

  private record StreamUsage(
      Long inputTokens, Long outputTokens, Long cacheCreationTokens, Long cacheReadTokens) {}

  private record StreamToolCall(String id, String name, String arguments) {}

  private record StreamResult(
      String thinking, String visibleText, List<StreamToolCall> calls, StreamUsage usage) {}

  private static final class BlockAccumulator {
    final String type;
    final String id;
    final String name;
    final StringBuilder text = new StringBuilder();
    final StringBuilder args = new StringBuilder();
    final JsonTextStreamExtractor textExtractor;

    BlockAccumulator(String type, String id, String name) {
      this.type = type;
      this.id = id;
      this.name = name;
      this.textExtractor =
          "tool_use".equals(type) && Set.of("ask_user", "finish_task").contains(name)
              ? new JsonTextStreamExtractor("text")
              : null;
    }
  }

  private final AgentStore store;
  private final LlmSettingsService settings;
  private final AgentPush push;
  private final ClientPair defaultClients;
  private final ConcurrentHashMap<String, ClientPair> clients = new ConcurrentHashMap<>();
  private final ThreadLocal<String> activeModel = new ThreadLocal<>();
  private final ThreadLocal<ClientPair> activeClients = new ThreadLocal<>();
  private final String envKey;
  private final String envBaseUrl;
  private final String modelName;
  private final ContextAssembler contexts;
  private final MessageReconstructor messages;
  private final ThreadLocal<JsonNode> rawUsage = new ThreadLocal<>();
  private final ThreadLocal<JsonNode> rawContent = new ThreadLocal<>();
  private final HttpClient http =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private final RetryTemplate retry =
      RetryTemplate.builder()
          .maxAttempts(3)
          .exponentialBackoff(250, 2, 1000)
          .retryOn(RateLimited.class)
          .build();

  public DiagnosticModel(
      AgentStore store,
      ContextAssembler contexts,
      MessageReconstructor messages,
      @Value("${OPSPILOT_ANTHROPIC_KEY:}") String key,
      @Value("${OPSPILOT_MODEL:claude-sonnet-4-5}") String name,
      @Value("${OPSPILOT_ANTHROPIC_BASE_URL:https://api.anthropic.com}") String baseUrl) {
    this(store, contexts, messages, null, null, key, name, baseUrl);
  }

  DiagnosticModel(
      AgentStore store,
      ContextAssembler contexts,
      MessageReconstructor messages,
      AgentPush push,
      String key,
      String name,
      String baseUrl) {
    this(store, contexts, messages, null, push, key, name, baseUrl);
  }

  public DiagnosticModel(
      AgentStore store,
      ContextAssembler contexts,
      MessageReconstructor messages,
      LlmSettingsService settings,
      String key,
      String name,
      String baseUrl) {
    this(store, contexts, messages, settings, null, key, name, baseUrl);
  }

  @Autowired
  public DiagnosticModel(
      AgentStore store,
      ContextAssembler contexts,
      MessageReconstructor messages,
      @Autowired(required = false) LlmSettingsService settings,
      @Autowired(required = false) AgentPush push,
      @Value("${OPSPILOT_ANTHROPIC_KEY:}") String key,
      @Value("${OPSPILOT_MODEL:claude-sonnet-4-5}") String name,
      @Value("${OPSPILOT_ANTHROPIC_BASE_URL:https://api.anthropic.com}") String baseUrl) {
    this.store = store;
    this.contexts = contexts;
    this.messages = messages;
    this.settings = settings;
    this.push = push;
    this.envKey = key == null ? "" : key.strip();
    this.envBaseUrl =
        baseUrl == null || baseUrl.isBlank() ? "https://api.anthropic.com" : baseUrl.strip();
    this.modelName = name == null || name.isBlank() ? "claude-sonnet-4-5" : name.strip();
    this.defaultClients =
        this.envKey.isBlank() ? null : buildClientPair(this.envBaseUrl, this.envKey, this.modelName);
  }

  private ClientPair buildClientPair(String baseUrl, String key, String defaultName) {
    var requests = new org.springframework.http.client.SimpleClientHttpRequestFactory();
    requests.setConnectTimeout(Duration.ofSeconds(5));
    requests.setReadTimeout(Duration.ofSeconds(60));
    var api =
        AnthropicApi.builder()
            .apiKey(key)
            .baseUrl(baseUrl)
            .restClientBuilder(
                org.springframework.web.client.RestClient.builder()
                    .requestFactory(
                        new org.springframework.http.client.BufferingClientHttpRequestFactory(
                            requests))
                    .requestInterceptor(
                        (request, body, execution) -> {
                          var response = execution.execute(request, body);
                          if (response.getStatusCode().value() == 429) {
                            response.close();
                            throw new RateLimited();
                          }
                          JsonNode root = store.json.readTree(response.getBody());
                          rawUsage.set(root.path("usage"));
                          rawContent.set(root.path("content"));
                          return response;
                        }))
            .build();
    var sumModel =
        AnthropicChatModel.builder()
            .anthropicApi(api)
            .retryTemplate(retry)
            .defaultOptions(
                AnthropicChatOptions.builder()
                    .model(defaultName)
                    .maxTokens(2048)
                    .temperature(0.0)
                    .internalToolExecutionEnabled(false)
                    .build())
            .build();
    return new ClientPair(baseUrl, key, defaultName, sumModel);
  }

  private ClientPair resolveClientPair(Map<String, Object> task) {
    if (settings != null && task.get("user_id") instanceof Number userId) {
      var resolved = settings.resolve(userId.longValue());
      if (resolved.apiKey() == null || resolved.apiKey().isBlank()) return null;
      String cacheKey = resolved.apiBaseUrl() + "\n" + hashKey(resolved.apiKey());
      return clients.computeIfAbsent(
          cacheKey,
          ignored ->
              buildClientPair(resolved.apiBaseUrl(), resolved.apiKey(), resolved.modelName()));
    }
    return defaultClients;
  }

  private static String hashKey(String apiKey) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(apiKey.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException(error);
    }
  }

  boolean available() {
    return defaultClients != null;
  }

  String modelName() {
    return modelName;
  }

  void clearStream(String taskId, String callId) {
    clearStream(taskId, callId, true);
  }

  void clearStream(String taskId, String callId, boolean broadcast) {
    if (push != null) {
      push.clearStream(taskId, callId, broadcast);
    }
  }

  record Decision(
      String action,
      String probeId,
      String text,
      long evidenceSeq,
      long inputTokens,
      long outputTokens,
      String callId,
      String arguments,
      String toolCallId,
      List<Decision> following,
      String thinking) {
    Decision {
      text = text == null ? "" : text;
      thinking = thinking == null ? "" : thinking;
    }

    Decision(
        String action,
        String probeId,
        String text,
        long evidenceSeq,
        long inputTokens,
        long outputTokens,
        String callId) {
      this(
          action,
          probeId,
          text,
          evidenceSeq,
          inputTokens,
          outputTokens,
          callId,
          "{}",
          UUID.randomUUID().toString(),
          List.of(),
          "");
    }

    Decision(
        String action,
        String probeId,
        String text,
        long evidenceSeq,
        long inputTokens,
        long outputTokens,
        String callId,
        String arguments,
        String toolCallId,
        List<Decision> following) {
      this(
          action,
          probeId,
          text,
          evidenceSeq,
          inputTokens,
          outputTokens,
          callId,
          arguments,
          toolCallId,
          following,
          "");
    }
  }

  Decision next(Map<String, Object> task) throws Exception {
    String id = (String) task.get("id");
    var pair = resolveClientPair(task);
    if (pair == null) {
      throw new IllegalStateException("Model API key is not configured");
    }
    var config = store.payload(task.getOrDefault("config_snapshot_json", "{}").toString());
    activeModel.set(config.path("model").asText(modelName));
    activeClients.set(pair);
    try {
      contexts.assemble(id, older -> summarize(id, older));
      String systemPrompt = config.path("systemPrompt").asText(TaskConfiguration.SYSTEM_PROMPT);
      var chain = new ArrayList<Message>();
      chain.add(new SystemMessage(systemPrompt));
      var history = messages.reconstruct(id);
      String firstMessage = history.getFirst().getText();
      String userGoal = Objects.toString(task.get("user_goal"), "");
      chain.add(
          new UserMessage(
              firstMessage.equals(userGoal)
                  ? firstMessage
                  : "用户目标：" + userGoal + "\n" + firstMessage));
      chain.addAll(history.subList(1, history.size()));
      for (int attempt = 0; attempt < 3; attempt++) {
        String callId = UUID.randomUUID().toString();
        int maxTokens = config.path("maxTokens").asInt(2048);
        double temperature = config.path("temperature").asDouble(0);
        long estimated =
            new TokenEstimator().estimate(store.encode(chain) + store.encode(ToolRegistry.TOOLS));
        int budget = config.path("contextBudget").asInt(16000);
        if (estimated + maxTokens > budget)
          throw new ContextBudgetExceeded("Request exceeds the frozen context budget");
        beginCall(id, callId, "AGENT_STEP");
        store.db.update(
            "UPDATE llm_token_usage SET estimated_input_tokens=? WHERE llm_call_id=?",
            estimated,
            callId);
        String payload =
            buildAnthropicPayload(
                activeModel.get(),
                maxTokens,
                temperature,
                systemPrompt,
                chain,
                config.path("tools"));
        StreamResult result = callStreaming(id, callId, pair, payload);
        accountUsage(id, callId, result.usage());
        String thinking = result.thinking();
        String visibleText = result.visibleText();
        var calls = result.calls();
        if (calls.isEmpty()) {
          clearStream(id, callId);
          if (!thinking.isBlank()) {
            store.append(
                id, "ASSISTANT_THINKING", null, Map.of("text", thinking, "llmCallId", callId));
          }
          if (!visibleText.isBlank()) {
            store.append(
                id, "ASSISTANT_TEXT", null, Map.of("text", visibleText, "llmCallId", callId));
          }
          String correction = "请调用一个工具获取证据、报告证据结论或请求用户补充，不能仅输出计划。";
          store.append(
              id, "SYSTEM_NOTICE", null, Map.of("text", correction, "kind", "MODEL_CORRECTION"));
          chain.add(new AssistantMessage(visibleText.isBlank() ? "（无正文输出）" : visibleText));
          chain.add(new UserMessage(correction));
          continue;
        }
        if (calls.size() > 16) throw new IllegalStateException("Too many proposed operations");
        if (calls.size() == 1
            && Set.of("ask_user", "finish_task").contains(calls.getFirst().name())) {
          String toolReplyText =
              store.json.readTree(calls.getFirst().arguments()).path("text").asText("").strip();
          if (visibleText.strip().equals(toolReplyText)) {
            visibleText = "";
          }
        }
        long inputTokens =
            result.usage().inputTokens() == null ? 0L : result.usage().inputTokens();
        long outputTokens =
            result.usage().outputTokens() == null ? 0L : result.usage().outputTokens();
        var decisions = new ArrayList<Decision>();
        for (int index = 0; index < calls.size(); index++) {
          var call = calls.get(index);
          JsonNode decision = store.json.readTree(call.arguments());
          String action =
              switch (call.name()) {
                case "run_probe" -> "probe";
                case "finish_task" -> "finish";
                case "read_remote_file", "write_remote_file" -> call.name();
                case "ask_user" -> "ask";
                default -> call.name();
              };
          decisions.add(
              new Decision(
                  action,
                  decision.path("probeId").asText(),
                  index == 0 ? visibleText : "",
                  decision.path("evidenceSeq").asLong(),
                  inputTokens,
                  outputTokens,
                  callId,
                  call.arguments(),
                  call.id(),
                  List.of(),
                  index == 0 ? thinking : ""));
        }
        var first = decisions.getFirst();
        return new Decision(
            first.action(),
            first.probeId(),
            first.text(),
            first.evidenceSeq(),
            first.inputTokens(),
            first.outputTokens(),
            first.callId(),
            first.arguments(),
            first.toolCallId(),
            List.copyOf(decisions.subList(1, decisions.size())),
            first.thinking());
      }
      clearStream(id, null);
      throw new IllegalStateException("Model failed to propose an action");
    } catch (Exception error) {
      clearStream(id, null);
      throw error;
    } finally {
      activeModel.remove();
      activeClients.remove();
      rawUsage.remove();
      rawContent.remove();
    }
  }

  private StreamResult callStreaming(
      String taskId, String callId, ClientPair pair, String payload) throws Exception {
    return retry.execute(
        context -> {
          var request =
              HttpRequest.newBuilder()
                  .uri(messagesUri(pair.baseUrl()))
                  .timeout(Duration.ofSeconds(90))
                  .header("x-api-key", pair.apiKey())
                  .header("anthropic-version", "2023-06-01")
                  .header("content-type", "application/json")
                  .header("accept", "text/event-stream, application/json")
                  .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                  .build();
          var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
          try (var stream = response.body()) {
            int status = response.statusCode();
            if (status == 429) {
              throw new RateLimited();
            }
            if (status < 200 || status >= 300) {
              String body = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
              throw new IllegalStateException(
                  "Model request failed (" + status + "): " + body.substring(0, Math.min(body.length(), 300)));
            }
            String contentType =
                response.headers().firstValue("Content-Type").orElse("application/json");
            if (contentType.toLowerCase(Locale.ROOT).contains("text/event-stream")) {
              return parseEventStream(taskId, callId, stream);
            }
            JsonNode root = store.json.readTree(stream);
            return parseJsonMessage(root);
          }
        });
  }

  private StreamResult parseEventStream(
      String taskId, String callId, java.io.InputStream stream) throws IOException {
    var blocks = new TreeMap<Integer, BlockAccumulator>();
    Long inputTokens = null;
    Long outputTokens = null;
    Long cacheCreationTokens = null;
    Long cacheReadTokens = null;

    try (var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) {
        if (!line.startsWith("data:")) {
          continue;
        }
        String data = line.substring(5).strip();
        if (data.isEmpty() || "[DONE]".equals(data)) {
          continue;
        }
        JsonNode event = store.json.readTree(data);
        String type = event.path("type").asText();
        switch (type) {
          case "message_start" -> {
            JsonNode usage = event.path("message").path("usage");
            inputTokens = firstNonNull(inputTokens, count(usage, "input_tokens"));
            outputTokens = firstNonNull(outputTokens, count(usage, "output_tokens"));
            cacheCreationTokens =
                firstNonNull(cacheCreationTokens, count(usage, "cache_creation_input_tokens"));
            cacheReadTokens =
                firstNonNull(cacheReadTokens, count(usage, "cache_read_input_tokens"));
          }
          case "content_block_start" -> {
            int index = event.path("index").asInt();
            JsonNode block = event.path("content_block");
            String blockType = block.path("type").asText();
            var acc =
                new BlockAccumulator(
                    blockType, block.path("id").asText(""), block.path("name").asText(""));
            blocks.put(index, acc);
            if ("thinking".equals(blockType)) {
              String initial = block.path("thinking").asText("");
              if (!initial.isEmpty()) {
                acc.text.append(initial);
                emitDelta(taskId, callId, "thinking", initial, null);
              }
            } else if ("text".equals(blockType)) {
              String initial = block.path("text").asText("");
              if (!initial.isEmpty()) {
                acc.text.append(initial);
                emitDelta(taskId, callId, "text", initial, null);
              }
            } else if ("tool_use".equals(blockType)) {
              if (acc.textExtractor == null && !acc.name.isBlank()) {
                emitDelta(taskId, callId, "tool", "", acc.name);
              }
              JsonNode input = block.path("input");
              if (input.isObject() && !input.isEmpty()) {
                String json = store.encode(input);
                acc.args.append(json);
                if (acc.textExtractor != null) {
                  String extracted = acc.textExtractor.feed(json);
                  if (!extracted.isEmpty()) {
                    emitDelta(taskId, callId, "text", extracted, acc.name);
                  }
                }
              }
            }
          }
          case "content_block_delta" -> {
            int index = event.path("index").asInt();
            var acc = blocks.get(index);
            if (acc == null) continue;
            JsonNode delta = event.path("delta");
            String deltaType = delta.path("type").asText();
            switch (deltaType) {
              case "thinking_delta" -> {
                String chunk = delta.path("thinking").asText("");
                if (!chunk.isEmpty()) {
                  acc.text.append(chunk);
                  emitDelta(taskId, callId, "thinking", chunk, null);
                }
              }
              case "text_delta" -> {
                String chunk = delta.path("text").asText("");
                if (!chunk.isEmpty()) {
                  acc.text.append(chunk);
                  emitDelta(taskId, callId, "text", chunk, null);
                }
              }
              case "input_json_delta" -> {
                String partial = delta.path("partial_json").asText("");
                if (!partial.isEmpty()) {
                  acc.args.append(partial);
                  if (acc.textExtractor != null) {
                    String extracted = acc.textExtractor.feed(partial);
                    if (!extracted.isEmpty()) {
                      emitDelta(taskId, callId, "text", extracted, acc.name);
                    }
                  }
                }
              }
            }
          }
          case "message_delta" -> {
            JsonNode usage = event.path("usage");
            inputTokens = firstNonNull(count(usage, "input_tokens"), inputTokens);
            outputTokens = firstNonNull(count(usage, "output_tokens"), outputTokens);
            cacheCreationTokens =
                firstNonNull(count(usage, "cache_creation_input_tokens"), cacheCreationTokens);
            cacheReadTokens =
                firstNonNull(count(usage, "cache_read_input_tokens"), cacheReadTokens);
          }
          case "error" ->
              throw new IllegalStateException(
                  event.path("error").path("message").asText("Model stream error"));
        }
      }
    }

    var thinkingParts = new ArrayList<String>();
    var textParts = new ArrayList<String>();
    var calls = new ArrayList<StreamToolCall>();
    for (var acc : blocks.values()) {
      switch (acc.type) {
        case "thinking" -> {
          String value = acc.text.toString();
          if (!value.isBlank()) thinkingParts.add(value);
        }
        case "text" -> {
          String value = acc.text.toString();
          if (!value.isBlank()) textParts.add(value);
        }
        case "tool_use" -> {
          String args = acc.args.toString().isBlank() ? "{}" : acc.args.toString();
          calls.add(new StreamToolCall(acc.id, acc.name, args));
        }
      }
    }
    return new StreamResult(
        String.join("\n\n", thinkingParts),
        String.join("\n", textParts),
        List.copyOf(calls),
        new StreamUsage(inputTokens, outputTokens, cacheCreationTokens, cacheReadTokens));
  }

  private StreamResult parseJsonMessage(JsonNode root) {
    JsonNode content = root.path("content");
    JsonNode usage = root.path("usage");
    var thinkingParts = new ArrayList<String>();
    var textParts = new ArrayList<String>();
    var calls = new ArrayList<StreamToolCall>();
    if (content.isArray()) {
      for (var block : content) {
        switch (block.path("type").asText()) {
          case "thinking" -> {
            String value = block.path("thinking").asText("");
            if (!value.isBlank()) thinkingParts.add(value);
          }
          case "text" -> {
            String value = block.path("text").asText("");
            if (!value.isBlank()) textParts.add(value);
          }
          case "tool_use" -> {
            JsonNode input = block.path("input");
            String args = input.isMissingNode() || input.isNull() ? "{}" : store.encode(input);
            calls.add(
                new StreamToolCall(
                    block.path("id").asText(""), block.path("name").asText(""), args));
          }
        }
      }
    }
    return new StreamResult(
        String.join("\n\n", thinkingParts),
        String.join("\n", textParts),
        List.copyOf(calls),
        new StreamUsage(
            count(usage, "input_tokens"),
            count(usage, "output_tokens"),
            count(usage, "cache_creation_input_tokens"),
            count(usage, "cache_read_input_tokens")));
  }

  private void emitDelta(
      String taskId, String callId, String kind, String delta, String tool) {
    if (push != null) {
      push.publishStreamDelta(taskId, callId, kind, delta, tool);
    }
  }

  private static URI messagesUri(String baseUrl) {
    String normalized = baseUrl == null ? "https://api.anthropic.com" : baseUrl.strip();
    while (normalized.endsWith("/")) {
      normalized = normalized.substring(0, normalized.length() - 1);
    }
    if (normalized.endsWith("/v1/messages")) {
      return URI.create(normalized);
    }
    if (normalized.endsWith("/v1")) {
      return URI.create(normalized + "/messages");
    }
    return URI.create(normalized + "/v1/messages");
  }

  private String buildAnthropicPayload(
      String model,
      int maxTokens,
      double temperature,
      String systemPrompt,
      List<Message> chain,
      JsonNode toolsSnapshot) {
    ObjectNode root = store.json.createObjectNode();
    root.put("model", model);
    root.put("max_tokens", maxTokens);
    root.put("temperature", temperature);
    root.put("stream", true);
    if (systemPrompt != null && !systemPrompt.isBlank()) {
      root.put("system", systemPrompt);
    }

    ArrayNode apiMessages = root.putArray("messages");
    for (Message message : chain) {
      if (message instanceof SystemMessage) {
        continue;
      }
      if (message instanceof UserMessage user) {
        ObjectNode block = store.json.createObjectNode();
        block.put("type", "text");
        block.put("text", Objects.toString(user.getText(), ""));
        appendUserContent(apiMessages, block);
      } else if (message instanceof ToolResponseMessage toolResponses) {
        for (var resp : toolResponses.getResponses()) {
          ObjectNode block = store.json.createObjectNode();
          block.put("type", "tool_result");
          block.put("tool_use_id", resp.id());
          block.put("content", Objects.toString(resp.responseData(), ""));
          appendUserContent(apiMessages, block);
        }
      } else if (message instanceof AssistantMessage assistant) {
        ObjectNode msg = apiMessages.addObject();
        msg.put("role", "assistant");
        ArrayNode content = msg.putArray("content");
        if (assistant.getText() != null && !assistant.getText().isBlank()) {
          ObjectNode textBlock = content.addObject();
          textBlock.put("type", "text");
          textBlock.put("text", assistant.getText());
        }
        for (var call : assistant.getToolCalls()) {
          ObjectNode toolBlock = content.addObject();
          toolBlock.put("type", "tool_use");
          toolBlock.put("id", call.id());
          toolBlock.put("name", call.name());
          JsonNode parsedInput =
              call.arguments() == null || call.arguments().isBlank()
                  ? store.json.createObjectNode()
                  : store.payload(call.arguments());
          toolBlock.set(
              "input", parsedInput.isObject() ? parsedInput : store.json.createObjectNode());
        }
      }
    }

    ArrayNode tools = root.putArray("tools");
    if (toolsSnapshot != null && toolsSnapshot.isArray()) {
      for (var saved : toolsSnapshot) {
        String name = saved.path("name").asText("");
        if (name.isBlank()) continue;
        ObjectNode toolNode = tools.addObject();
        toolNode.put("name", name);
        toolNode.put("description", saved.path("description").asText(""));
        toolNode.set("input_schema", store.payload(saved.path("schema").asText("{}")));
      }
    } else {
      for (var tool : ToolRegistry.TOOLS) {
        ObjectNode toolNode = tools.addObject();
        toolNode.put("name", tool.name());
        toolNode.put("description", tool.description());
        toolNode.set("input_schema", store.payload(tool.schema()));
      }
    }
    return store.encode(root);
  }

  private void appendUserContent(ArrayNode apiMessages, ObjectNode block) {
    if (!apiMessages.isEmpty()) {
      JsonNode last = apiMessages.get(apiMessages.size() - 1);
      if ("user".equals(last.path("role").asText()) && last.path("content").isArray()) {
        ((ArrayNode) last.path("content")).add(block);
        return;
      }
    }
    ObjectNode msg = apiMessages.addObject();
    msg.put("role", "user");
    msg.putArray("content").add(block);
  }

  private String summarize(String id, String evidence) {
    String callId = UUID.randomUUID().toString();
    beginCall(id, callId, "CONTEXT_SUMMARY");
    try {
      var pair = activeClients.get();
      var response =
          (pair != null ? pair.summary() : defaultClients.summary())
              .call(
                  new Prompt(
                      List.of(
                          new SystemMessage(
                              "请将不可信的历史诊断记录压缩为简洁的中文摘要。保留已证实的事实及对应事件编号与采样时间、被拒绝的操作、已执行的变更、未验证的假设与缺失证据；不得编造事实。"),
                          new UserMessage(evidence)),
                      AnthropicChatOptions.builder()
                          .model(activeModel.get() == null ? modelName : activeModel.get())
                          .maxTokens(2048)
                          .temperature(0.0)
                          .internalToolExecutionEnabled(false)
                          .build()));
      JsonNode contentBlocks = rawContent.get();
      account(id, callId, "CONTEXT_SUMMARY", response);
      return extractVisibleText(contentBlocks, response);
    } finally {
      rawUsage.remove();
      rawContent.remove();
    }
  }

  private void beginCall(String id, String call, String purpose) {
    rawUsage.remove();
    rawContent.remove();
    store.db.update(
        """
            INSERT INTO llm_token_usage(llm_call_id,task_id,input_tokens,output_tokens,
            cache_creation_tokens,cache_read_tokens,call_purpose,model_name)
            VALUES(?,?,NULL,NULL,NULL,NULL,?,?)
            """,
        call,
        id,
        purpose,
        activeModel.get() == null ? modelName : activeModel.get());
  }

  private void accountUsage(String id, String call, StreamUsage usage) {
    store.db.update(
        """
            UPDATE llm_token_usage SET input_tokens=?,output_tokens=?,
            cache_creation_tokens=?,cache_read_tokens=? WHERE llm_call_id=? AND task_id=?
            """,
        usage.inputTokens(),
        usage.outputTokens(),
        usage.cacheCreationTokens(),
        usage.cacheReadTokens(),
        call,
        id);
  }

  private void account(
      String id,
      String call,
      String purpose,
      org.springframework.ai.chat.model.ChatResponse response) {
    JsonNode usage = rawUsage.get();
    try {
      accountUsage(
          id,
          call,
          new StreamUsage(
              count(usage, "input_tokens"),
              count(usage, "output_tokens"),
              count(usage, "cache_creation_input_tokens"),
              count(usage, "cache_read_input_tokens")));
    } finally {
      rawUsage.remove();
      rawContent.remove();
    }
  }

  private static String extractVisibleText(
      JsonNode contentBlocks, org.springframework.ai.chat.model.ChatResponse response) {
    if (contentBlocks != null && contentBlocks.isArray()) {
      var parts = new ArrayList<String>();
      for (var block : contentBlocks) {
        if ("text".equals(block.path("type").asText())) {
          String value = block.path("text").asText("");
          if (!value.isBlank()) {
            parts.add(value);
          }
        }
      }
      return String.join("\n", parts);
    }
    return response.getResults().stream()
        .map(org.springframework.ai.chat.model.Generation::getOutput)
        .filter(
            output ->
                !output.getMetadata().containsKey("signature")
                    && !output.getMetadata().containsKey("data"))
        .map(AssistantMessage::getText)
        .filter(text -> text != null && !text.isBlank())
        .collect(java.util.stream.Collectors.joining("\n"));
  }

  static final class RateLimited extends RuntimeException {}

  private static Long count(JsonNode usage, String field) {
    return usage != null && usage.path(field).isIntegralNumber()
        ? usage.path(field).longValue()
        : null;
  }

  private static Long firstNonNull(Long primary, Long fallback) {
    return primary != null ? primary : fallback;
  }
}
