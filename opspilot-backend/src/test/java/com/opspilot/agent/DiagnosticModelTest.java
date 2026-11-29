package com.opspilot.agent;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.jdbc.core.JdbcTemplate;

class DiagnosticModelTest {
  @Test
  void nativeToolResponseIsReturnedForApprovalWithoutInvokingCallbacks() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var requests = new ArrayList<String>();
    server.createContext(
        "/v1/messages",
        exchange -> {
          requests.add(
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          if (requests.size() == 1) {
            byte[] rejected =
                "{\"error\":{\"type\":\"rate_limit_error\",\"message\":\"fixture\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(429, rejected.length);
            exchange.getResponseBody().write(rejected);
            exchange.close();
            return;
          }
          byte[] response =
              ("""
                {"id":"msg_test","type":"message","role":"assistant","model":"claude-test",
                "content":[{"type":"tool_use","id":"toolu_test","name":"run_probe","input":{"probeId":"memory"}},
                {"type":"tool_use","id":"toolu_2","name":"run_probe","input":{"probeId":"load"}},
                {"type":"tool_use","id":"toolu_3","name":"run_probe","input":{"probeId":"processes"}}],
                "stop_reason":"tool_use","usage":{"input_tokens":101,"output_tokens":22,"cache_creation_input_tokens":12,"cache_read_input_tokens":34}}
                """)
                  .getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, response.length);
          exchange.getResponseBody().write(response);
          exchange.close();
        });
    server.start();
    try {
      var db = mock(JdbcTemplate.class);
      var store =
          new AgentStore(
              db, new ObjectMapper(), mock(org.springframework.beans.factory.ObjectProvider.class));
      var contexts = mock(ContextAssembler.class);
      when(contexts.assemble(eq("task"), any())).thenReturn("recorded facts");
      var messages = mock(MessageReconstructor.class);
      when(messages.reconstruct("task")).thenReturn(List.of(new UserMessage("diagnose")));
      var model =
          new DiagnosticModel(
              store,
              contexts,
              messages,
              "local-test-only",
              "claude-test",
              "http://127.0.0.1:" + server.getAddress().getPort());
      var result = model.next(Map.of("id", "task", "user_goal", "diagnose"));
      assertThat(result.action()).isEqualTo("probe");
      assertThat(result.probeId()).isEqualTo("memory");
      assertThat(result.inputTokens()).isEqualTo(101);
      assertThat(requests).hasSize(2);
      assertThat(result.following()).hasSize(2);
      assertThat(
              mockingDetails(db).getInvocations().stream()
                  .filter(
                      invocation ->
                          invocation.getMethod().getName().equals("update")
                              && invocation
                                  .getArgument(0)
                                  .toString()
                                  .contains("INSERT INTO llm_token_usage"))
                  .count())
          .isEqualTo(1);
      var accounting =
          mockingDetails(db).getInvocations().stream()
              .filter(
                  invocation ->
                      invocation.getMethod().getName().equals("update")
                          && invocation
                              .getArgument(0)
                              .toString()
                              .contains("cache_creation_tokens=?"))
              .findFirst()
              .orElseThrow();
      assertThat(accounting.getArgument(3, Object.class)).isEqualTo(12L);
      assertThat(accounting.getArgument(4, Object.class)).isEqualTo(34L);
      assertThat(requests.getFirst()).contains("run_probe", "finish_task", "ask_user");
    } finally {
      server.stop(0);
    }
  }

  @Test
  void openingStatementIsPersistedAndCorrectedBeforeReturningAnAction() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var requests = new java.util.concurrent.atomic.AtomicInteger();
    server.createContext(
        "/v1/messages",
        exchange -> {
          exchange.getRequestBody().readAllBytes();
          boolean first = requests.incrementAndGet() == 1;
          String content =
              first
                  ? "[{\"type\":\"text\",\"text\":\"我来检查一下\"}]"
                  : "[{\"type\":\"tool_use\",\"id\":\"toolu_ask\",\"name\":\"ask_user\",\"input\":{\"text\":\"请提供具体故障现象\"}}]";
          byte[] body =
              ("{\"id\":\"msg_fixture\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"test\",\"content\":"
                      + content
                      + ",\"stop_reason\":\""
                      + (first ? "end_turn" : "tool_use")
                      + "\",\"usage\":{\"input_tokens\":10,\"output_tokens\":5}}")
                  .getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();
    try {
      var db = mock(JdbcTemplate.class);
      var store =
          spy(
              new AgentStore(
                  db,
                  new ObjectMapper(),
                  mock(org.springframework.beans.factory.ObjectProvider.class)));
      doNothing().when(store).append(anyString(), anyString(), nullable(String.class), any());
      var contexts = mock(ContextAssembler.class);
      var messages = mock(MessageReconstructor.class);
      when(messages.reconstruct("task")).thenReturn(List.of(new UserMessage("diagnose")));
      var model =
          new DiagnosticModel(
              store,
              contexts,
              messages,
              "fixture",
              "test",
              "http://127.0.0.1:" + server.getAddress().getPort());
      assertThat(model.next(Map.of("id", "task", "user_goal", "diagnose")).action())
          .isEqualTo("ask");
      assertThat(requests.get()).isEqualTo(2);
      verify(store).append(eq("task"), eq("ASSISTANT_TEXT"), isNull(), any());
      verify(store).append(eq("task"), eq("SYSTEM_NOTICE"), isNull(), any());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void separatesThinkingFromVisibleTextAndAvoidsDuplicatingGreeting() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var requests = new ArrayList<String>();
    var mode = new java.util.concurrent.atomic.AtomicInteger();
    server.createContext(
        "/v1/messages",
        exchange -> {
          requests.add(
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          String content =
              switch (mode.getAndIncrement()) {
                case 0 ->
                    """
                    [{"type":"thinking","thinking":"用户只是在打招呼。\\n可以直接回复。","signature":"sig_1"},
                     {"type":"tool_use","id":"toolu_hi","name":"ask_user","input":{"text":"你好，有什么可以帮你？"}}]
                    """;
                case 1 ->
                    """
                    [{"type":"thinking","thinking":"先看内存","signature":"sig_2"},
                     {"type":"text","text":"我来检查内存"},
                     {"type":"tool_use","id":"toolu_mem","name":"run_probe","input":{"probeId":"memory"}}]
                    """;
                default ->
                    """
                    [{"type":"thinking","thinking":"思考中","signature":"sig_3"},
                     {"type":"text","text":"你好"},
                     {"type":"tool_use","id":"toolu_dup","name":"ask_user","input":{"text":"你好"}}]
                    """;
              };
          byte[] body =
              ("{\"id\":\"msg_thinking\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"test\",\"content\":"
                      + content
                      + ",\"stop_reason\":\"tool_use\",\"usage\":{\"input_tokens\":10,\"output_tokens\":5}}")
                  .getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();
    try {
      var db = mock(JdbcTemplate.class);
      var store =
          new AgentStore(
              db, new ObjectMapper(), mock(org.springframework.beans.factory.ObjectProvider.class));
      var contexts = mock(ContextAssembler.class);
      var messages = mock(MessageReconstructor.class);
      when(messages.reconstruct("task")).thenReturn(List.of(new UserMessage("你好")));
      var model =
          new DiagnosticModel(
              store,
              contexts,
              messages,
              "fixture",
              "test",
              "http://127.0.0.1:" + server.getAddress().getPort());

      var first = model.next(Map.of("id", "task", "user_goal", "你好"));
      assertThat(first.action()).isEqualTo("ask");
      assertThat(first.thinking()).isEqualTo("用户只是在打招呼。\n可以直接回复。");
      assertThat(first.text()).isEmpty();
      assertThat(requests.getFirst()).doesNotContain("User goal:");

      var second = model.next(Map.of("id", "task", "user_goal", "你好"));
      assertThat(second.action()).isEqualTo("probe");
      assertThat(second.thinking()).isEqualTo("先看内存");
      assertThat(second.text()).isEqualTo("我来检查内存");

      var third = model.next(Map.of("id", "task", "user_goal", "你好"));
      assertThat(third.action()).isEqualTo("ask");
      assertThat(third.thinking()).isEqualTo("思考中");
      assertThat(third.text()).isEmpty();
    } finally {
      server.stop(0);
    }
  }

  @Test
  void jsonTextStreamExtractorHandlesSplitEscapesAndNestedFields() {
    var extractor = new JsonTextStreamExtractor("text");
    String json =
        "{\"evidenceSeq\":12,\"nested\":{\"text\":\"ignore\"},\"text\":\"你好\\n\\\"世界\\\"\\\\\\u4e2d\\u6587\"}";
    var emitted = new StringBuilder();
    for (int i = 0; i < json.length(); i++) {
      emitted.append(extractor.feed(json.substring(i, i + 1)));
    }
    assertThat(emitted.toString()).isEqualTo("你好\n\"世界\"\\中文");
  }

  @Test
  void streamsSseThinkingAndToolTextDeltasIntoAgentPush() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/messages",
        exchange -> {
          exchange.getRequestBody().readAllBytes();
          String sse =
              String.join(
                  "\n\n",
                  "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_sse\",\"usage\":{\"input_tokens\":45,\"cache_creation_input_tokens\":5,\"cache_read_input_tokens\":10}}}",
                  "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}",
                  "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"先分析\"}}",
                  "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"需求\"}}",
                  "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}",
                  "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_sse\",\"name\":\"ask_user\",\"input\":{}}}",
                  "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"te\"}}",
                  "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"xt\\\":\\\"你好\"}}",
                  "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"！\\\"}\"}}",
                  "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":1}",
                  "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":18}}",
                  "event: message_stop\ndata: {\"type\":\"message_stop\"}",
                  "");
          byte[] body = sse.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();
    try {
      var db = mock(JdbcTemplate.class);
      var store =
          new AgentStore(
              db, new ObjectMapper(), mock(org.springframework.beans.factory.ObjectProvider.class));
      var contexts = mock(ContextAssembler.class);
      var messages = mock(MessageReconstructor.class);
      when(messages.reconstruct("task")).thenReturn(List.of(new UserMessage("你好")));
      var push = mock(AgentPush.class);
      var model =
          new DiagnosticModel(
              store,
              contexts,
              messages,
              push,
              "fixture",
              "test",
              "http://127.0.0.1:" + server.getAddress().getPort());

      var result = model.next(Map.of("id", "task", "user_goal", "你好"));
      assertThat(result.action()).isEqualTo("ask");
      assertThat(result.thinking()).isEqualTo("先分析需求");
      assertThat(result.arguments()).isEqualTo("{\"text\":\"你好！\"}");
      assertThat(result.inputTokens()).isEqualTo(45L);
      assertThat(result.outputTokens()).isEqualTo(18L);
      verify(push).publishStreamDelta(eq("task"), anyString(), eq("thinking"), eq("先分析"), isNull());
      verify(push).publishStreamDelta(eq("task"), anyString(), eq("thinking"), eq("需求"), isNull());
      verify(push)
          .publishStreamDelta(eq("task"), anyString(), eq("text"), eq("你好"), eq("ask_user"));
      verify(push)
          .publishStreamDelta(eq("task"), anyString(), eq("text"), eq("！"), eq("ask_user"));
    } finally {
      server.stop(0);
    }
  }
}
