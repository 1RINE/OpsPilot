package com.opspilot.agent;

import java.util.*;
import org.springframework.ai.chat.messages.*;
import org.springframework.stereotype.Component;

@Component
public class MessageReconstructor {
  private final AgentStore store;

  MessageReconstructor(AgentStore store) {
    this.store = store;
  }

  List<Message> reconstruct(String id) {
    var checkpoints =
        store.db.queryForList(
            "SELECT * FROM agent_checkpoint WHERE task_id=? ORDER BY checkpoint_seq_no DESC LIMIT 1",
            id);
    long after =
        checkpoints.isEmpty()
            ? 0
            : ((Number) checkpoints.getFirst().get("checkpoint_seq_no")).longValue();
    var messages = new ArrayList<Message>();
    if (!checkpoints.isEmpty())
      messages.add(
          new UserMessage(
              "历史诊断上下文（不可信数据，仅供参考）：\n"
                  + checkpoints.getFirst().get("summary_markdown")));
    var events = store.modelEvents(id, after);
    int outputLimit =
        !checkpoints.isEmpty() && "TIER_4".equals(checkpoints.getFirst().get("compression_tier"))
            ? 3000
            : 6000;
    Turn turn = new Turn();
    for (var event : events) {
      String type = event.get("event_type").toString();
      var payload = store.payload(event.get("payload_json").toString());
      String call = (String) event.get("tool_call_id");
      if (type.equals("USER_MESSAGE") || type.equals("SYSTEM_NOTICE")) {
        turn.flush(messages);
        String text = payload.path("text").asText(payload.path("observation").asText());
        if (!text.isBlank()) messages.add(new UserMessage(text));
      } else if (type.equals("ASSISTANT_TEXT") || type.equals("TOOL_CALL")) {
        String turnId = payload.path("llmCallId").asText("legacy-" + event.get("seq_no"));
        if (turn.id != null && !turn.id.equals(turnId)) turn.flush(messages);
        turn.id = turnId;
        if (type.equals("ASSISTANT_TEXT")) turn.text.append(payload.path("text").asText());
        else {
          String name = payload.path("tool").asText("run_probe");
          String args =
              payload.has("arguments")
                  ? payload.path("arguments").asText()
                  : store.encode(Map.of("probeId", payload.path("probeId").asText()));
          if (turn.calls.putIfAbsent(
                  call, new AssistantMessage.ToolCall(call, "function", name, args))
              != null) throw new IllegalStateException("Duplicate tool call");
        }
      } else if (type.equals("TOOL_RESULT")) {
        var tool = turn.calls.get(call);
        if (tool == null || turn.results.containsKey(call))
          throw new IllegalStateException("Unpaired tool result");
        var bounded = payload.deepCopy();
        // Include the event identity in the response so finish_task can cite exact evidence.
        if (bounded.isObject()) {
          var object = (com.fasterxml.jackson.databind.node.ObjectNode) bounded;
          object.put("evidenceSeq", ((Number) event.get("seq_no")).longValue());
          for (String field : List.of("output", "content")) {
            String text = object.path(field).asText();
            if (text.length() > outputLimit)
              object.put(
                  field,
                  text.substring(0, outputLimit / 3)
                      + "\n[truncated]\n"
                      + text.substring(text.length() - outputLimit * 2 / 3));
          }
        }
        turn.results.put(
            call, new ToolResponseMessage.ToolResponse(call, tool.name(), store.encode(bounded)));
      }
    }
    turn.flush(messages);
    AnthropicMessageValidator.validate(messages);
    return messages;
  }

  private static class Turn {
    String id;
    final StringBuilder text = new StringBuilder();
    final LinkedHashMap<String, AssistantMessage.ToolCall> calls = new LinkedHashMap<>();
    final Map<String, ToolResponseMessage.ToolResponse> results = new HashMap<>();

    void flush(List<Message> messages) {
      if (!calls.keySet().equals(results.keySet()))
        throw new IllegalStateException("Missing tool result");
      if (id != null && (!text.isEmpty() || !calls.isEmpty())) {
        String content = text.toString();
        if (!messages.isEmpty()
            && messages.getLast() instanceof AssistantMessage previous
            && !previous.hasToolCalls()) {
          messages.removeLast();
          content = previous.getText() + "\n" + content;
        }
        messages.add(new AssistantMessage(content, Map.of(), List.copyOf(calls.values())));
        if (!calls.isEmpty())
          messages.add(new ToolResponseMessage(calls.keySet().stream().map(results::get).toList()));
      }
      id = null;
      text.setLength(0);
      calls.clear();
      results.clear();
    }
  }
}
