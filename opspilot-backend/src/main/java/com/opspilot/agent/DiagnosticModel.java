package com.opspilot.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.opspilot.auth.LlmSettingsService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.anthropic.api.AnthropicApi;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class DiagnosticModel {
  private record ClientPair(AnthropicChatModel chat, AnthropicChatModel summary) {}

  private final AgentStore store;
  private final LlmSettingsService settings;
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

  public DiagnosticModel(
      AgentStore store,
      ContextAssembler contexts,
      MessageReconstructor messages,
      @Value("${OPSPILOT_ANTHROPIC_KEY:}") String key,
      @Value("${OPSPILOT_MODEL:claude-sonnet-4-5}") String name,
      @Value("${OPSPILOT_ANTHROPIC_BASE_URL:https://api.anthropic.com}") String baseUrl) {
    this(store, contexts, messages, null, key, name, baseUrl);
  }

  @Autowired
  public DiagnosticModel(
      AgentStore store,
      ContextAssembler contexts,
      MessageReconstructor messages,
      @Autowired(required = false) LlmSettingsService settings,
      @Value("${OPSPILOT_ANTHROPIC_KEY:}") String key,
      @Value("${OPSPILOT_MODEL:claude-sonnet-4-5}") String name,
      @Value("${OPSPILOT_ANTHROPIC_BASE_URL:https://api.anthropic.com}") String baseUrl) {
    this.store = store;
    this.contexts = contexts;
    this.messages = messages;
    this.settings = settings;
    this.envKey = key == null ? "" : key.strip();
    this.envBaseUrl = baseUrl == null || baseUrl.isBlank() ? "https://api.anthropic.com" : baseUrl.strip();
    this.modelName = name == null || name.isBlank() ? "claude-sonnet-4-5" : name.strip();
    this.defaultClients = this.envKey.isBlank() ? null : buildClientPair(this.envBaseUrl, this.envKey, this.modelName);
  }

  private ClientPair buildClientPair(String baseUrl, String key, String defaultName) {
    var requests = new org.springframework.http.client.SimpleClientHttpRequestFactory();
    requests.setConnectTimeout(java.time.Duration.ofSeconds(5));
    requests.setReadTimeout(java.time.Duration.ofSeconds(60));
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
    var chatModel =
        AnthropicChatModel.builder()
            .anthropicApi(api)
            .retryTemplate(
                org.springframework.retry.support.RetryTemplate.builder()
                    .maxAttempts(3)
                    .exponentialBackoff(250, 2, 1000)
                    .retryOn(RateLimited.class)
                    .build())
            .defaultOptions(
                AnthropicChatOptions.builder()
                    .model(defaultName)
                    .maxTokens(2048)
                    .temperature(0.0)
                    .internalToolExecutionEnabled(false)
                    .build())
            .build();
    var sumModel =
        AnthropicChatModel.builder()
            .anthropicApi(api)
            .retryTemplate(
                org.springframework.retry.support.RetryTemplate.builder()
                    .maxAttempts(3)
                    .exponentialBackoff(250, 2, 1000)
                    .retryOn(RateLimited.class)
                    .build())
            .defaultOptions(
                AnthropicChatOptions.builder()
                    .model(defaultName)
                    .maxTokens(2048)
                    .temperature(0.0)
                    .internalToolExecutionEnabled(false)
                    .build())
            .build();
    return new ClientPair(chatModel, sumModel);
  }

  private ClientPair resolveClientPair(Map<String, Object> task) {
    if (settings != null && task.get("user_id") instanceof Number userId) {
      var resolved = settings.resolve(userId.longValue());
      if (resolved.apiKey() == null || resolved.apiKey().isBlank()) return null;
      String cacheKey = resolved.apiBaseUrl() + "\n" + hashKey(resolved.apiKey());
      return clients.computeIfAbsent(
          cacheKey, ignored -> buildClientPair(resolved.apiBaseUrl(), resolved.apiKey(), resolved.modelName()));
    }
    return defaultClients;
  }

  private static String hashKey(String apiKey) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(apiKey.getBytes(StandardCharsets.UTF_8));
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
      var system =
          new SystemMessage(config.path("systemPrompt").asText(TaskConfiguration.SYSTEM_PROMPT));
      var chain = new ArrayList<Message>();
      chain.add(system);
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
        var prompt =
            new Prompt(
                chain,
                AnthropicChatOptions.builder()
                    .model(activeModel.get())
                    .temperature(config.path("temperature").asDouble(0))
                    .maxTokens(config.path("maxTokens").asInt(2048))
                    .toolCallbacks(ToolRegistry.callbacks(config.path("tools")))
                    .internalToolExecutionEnabled(false)
                    .build());
        long estimated =
            new TokenEstimator().estimate(store.encode(chain) + store.encode(ToolRegistry.TOOLS));
        int budget = config.path("contextBudget").asInt(16000);
        if (estimated + config.path("maxTokens").asInt(2048) > budget)
          throw new ContextBudgetExceeded("Request exceeds the frozen context budget");
        beginCall(id, callId, "AGENT_STEP");
        store.db.update(
            "UPDATE llm_token_usage SET estimated_input_tokens=? WHERE llm_call_id=?",
            estimated,
            callId);
        var response = pair.chat().call(prompt);
        JsonNode contentBlocks = rawContent.get();
        account(id, callId, "AGENT_STEP", response);
        var usage = response.getMetadata().getUsage();
        String thinking = extractThinking(contentBlocks, response);
        String visibleText = extractVisibleText(contentBlocks, response);
        var calls =
            response.getResults().stream()
                .flatMap(generation -> generation.getOutput().getToolCalls().stream())
                .toList();
        if (calls.isEmpty()) {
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
                  usage.getPromptTokens(),
                  usage.getCompletionTokens(),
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
      throw new IllegalStateException("Model failed to propose an action");
    } finally {
      activeModel.remove();
      activeClients.remove();
      rawUsage.remove();
      rawContent.remove();
    }
  }

  private static org.springframework.ai.tool.ToolCallback tool(
      String name, String description, String schema) {
    return new org.springframework.ai.tool.ToolCallback() {
      @Override
      public org.springframework.ai.tool.definition.ToolDefinition getToolDefinition() {
        return org.springframework.ai.tool.definition.ToolDefinition.builder()
            .name(name)
            .description(description)
            .inputSchema(schema)
            .build();
      }

      @Override
      public String call(String input) {
        throw new IllegalStateException("Tools must pass the server approval gate");
      }
    };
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

  private void account(
      String id,
      String call,
      String purpose,
      org.springframework.ai.chat.model.ChatResponse response) {
    JsonNode usage = rawUsage.get();
    try {
      store.db.update(
          """
                UPDATE llm_token_usage SET input_tokens=?,output_tokens=?,
                cache_creation_tokens=?,cache_read_tokens=? WHERE llm_call_id=? AND task_id=?
                """,
          count(usage, "input_tokens"),
          count(usage, "output_tokens"),
          count(usage, "cache_creation_input_tokens"),
          count(usage, "cache_read_input_tokens"),
          call,
          id);
    } finally {
      rawUsage.remove();
      rawContent.remove();
    }
  }

  private static String extractThinking(
      JsonNode contentBlocks, org.springframework.ai.chat.model.ChatResponse response) {
    if (contentBlocks != null && contentBlocks.isArray()) {
      var parts = new ArrayList<String>();
      for (var block : contentBlocks) {
        if ("thinking".equals(block.path("type").asText())) {
          String value = block.path("thinking").asText("");
          if (!value.isBlank()) {
            parts.add(value);
          }
        }
      }
      return String.join("\n\n", parts);
    }
    return response.getResults().stream()
        .map(org.springframework.ai.chat.model.Generation::getOutput)
        .filter(output -> output.getMetadata().containsKey("signature"))
        .map(AssistantMessage::getText)
        .filter(text -> text != null && !text.isBlank())
        .collect(java.util.stream.Collectors.joining("\n\n"));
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
}
