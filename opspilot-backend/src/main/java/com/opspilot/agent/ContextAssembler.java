package com.opspilot.agent;

import java.util.*;
import java.util.function.Function;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class ContextAssembler {
  private final AgentStore store;
  private final TransactionTemplate tx;
  private final TokenEstimator estimator;
  private final int defaultBudget;

  ContextAssembler(
      AgentStore store,
      TransactionTemplate tx,
      TokenEstimator estimator,
      @Value("${OPSPILOT_CONTEXT_BUDGET:16000}") int budget) {
    this.store = store;
    this.tx = tx;
    this.estimator = estimator;
    this.defaultBudget = budget;
  }

  private record Group(long first, long last, List<Map<String, Object>> events) {}

  String assemble(String id, Function<String, String> summarize) {
    var task = store.db.queryForMap("SELECT config_snapshot_json FROM agent_task WHERE id=?", id);
    var config = store.payload(task.get("config_snapshot_json").toString());
    int budget = config.path("contextBudget").asInt(defaultBudget);
    var checkpoint =
        store.db.queryForList(
            "SELECT * FROM agent_checkpoint WHERE task_id=? ORDER BY checkpoint_seq_no DESC LIMIT 1",
            id);
    long covered =
        checkpoint.isEmpty()
            ? 0
            : ((Number) checkpoint.getFirst().get("checkpoint_seq_no")).longValue();
    String previous =
        checkpoint.isEmpty() ? "" : checkpoint.getFirst().get("summary_markdown").toString();
    var groups = groups(store.modelEvents(id, covered));
    var usage =
        store.db.queryForList(
            "SELECT input_tokens,estimated_input_tokens FROM llm_token_usage WHERE task_id=? AND input_tokens IS NOT NULL AND estimated_input_tokens>0 ORDER BY created_at DESC LIMIT 1",
            id);
    double factor =
        usage.isEmpty()
            ? 1
            : estimator.calibration(
                (Number) usage.getFirst().get("input_tokens"),
                (Number) usage.getFirst().get("estimated_input_tokens"));
    String assembled = previous + "\n" + render(groups, 6000);
    if (fits(assembled, budget, factor)) return assembled;
    // Drop only complete, superseded read-only turns. Keep recent four turns and all
    // changes/errors.
    var fingerprints = new HashSet<String>();
    var pruned = new ArrayList<Group>();
    for (int index = groups.size() - 1; index >= 0; index--) {
      Group group = groups.get(index);
      String fingerprint = readFingerprint(group);
      if (fingerprint != null && !fingerprints.add(fingerprint) && index < groups.size() - 4)
        pruned.add(group);
    }
    if (!pruned.isEmpty()) {
      tx.executeWithoutResult(
          transaction -> {
            store.lock(id);
            for (var group : pruned)
              store.db.update(
                  "INSERT IGNORE INTO agent_context_pruning(task_id,first_seq,last_seq,reason) VALUES(?,?,?,'SUPERSEDED_READ')",
                  id,
                  group.first(),
                  group.last());
            store.event(
                id,
                "CONTEXT_COMPRESSED",
                null,
                Map.of("tier", "TIER_2", "removedGroups", pruned.size()));
          });
      groups.removeAll(pruned);
    }
    assembled = previous + "\n" + render(groups, 6000);
    if (fits(assembled, budget, factor)) return assembled;
    int preserve = Math.min(4, Math.max(1, groups.size() - 1));
    int split = groups.size() - preserve;
    if (split <= 0) throw new ContextBudgetExceeded("Context budget exhausted");
    String older = previous + "\n" + render(groups.subList(0, split), 6000);
    if (estimator.estimate(older) > Math.max(32000, budget * 2L))
      throw new ContextBudgetExceeded("Summary input budget exhausted");
    String summary = summarize.apply(older);
    if (summary == null || summary.isBlank())
      throw new IllegalStateException("Empty context summary");
    String tier = "TIER_3";
    String recent = render(groups.subList(split, groups.size()), 6000);
    long seq = groups.get(split - 1).last();
    if (!fits(summary + "\n" + recent, (int) (budget * .8), factor)) {
      tier = "TIER_4";
      // Summarize the additional complete turns before reducing the recent window.
      int aggressiveSplit = Math.max(split, groups.size() - 1);
      summary =
          summarize.apply(summary + "\n" + render(groups.subList(split, aggressiveSplit), 3000));
      if (summary == null || summary.isBlank())
        throw new IllegalStateException("Empty compressed summary");
      split = aggressiveSplit;
      seq = groups.get(split - 1).last();
      recent = render(groups.subList(split, groups.size()), 3000);
    }
    if (!fits(summary + "\n" + recent, budget, factor))
      throw new ContextBudgetExceeded("Compressed context budget exhausted");
    long last = seq;
    String saved = summary, compression = tier;
    tx.executeWithoutResult(
        transaction -> {
          store.lock(id);
          store.db.update(
              "INSERT INTO agent_checkpoint(task_id,checkpoint_seq_no,compression_tier,summary_markdown,estimated_tokens) VALUES(?,?,?,?,?)",
              id,
              last,
              compression,
              saved,
              estimator.estimate(saved));
          store.event(
              id, "CONTEXT_COMPRESSED", null, Map.of("tier", compression, "coveredSeq", last));
        });
    return summary + "\n" + recent;
  }

  private boolean fits(String value, int budget, double factor) {
    return estimator.estimate(value) * factor <= budget - 2048;
  }

  private List<Group> groups(List<Map<String, Object>> events) {
    var groups = new ArrayList<Group>();
    var current = new ArrayList<Map<String, Object>>();
    var pending = new HashSet<String>();
    String turn = null;
    for (var event : events) {
      String type = event.get("event_type").toString();
      if (!Set.of("USER_MESSAGE", "ASSISTANT_TEXT", "TOOL_CALL", "TOOL_RESULT", "SYSTEM_NOTICE")
          .contains(type)) continue;
      var value = store.payload(event.get("payload_json").toString());
      if (!type.equals("TOOL_RESULT")) {
        String next = value.path("llmCallId").asText("legacy-" + event.get("seq_no"));
        if (turn != null && !turn.equals(next)) {
          if (!pending.isEmpty()) throw new IllegalStateException("Unresolved tool calls");
          groups.add(group(current));
          current = new ArrayList<>();
        }
        turn = next;
      }
      current.add(event);
      String call = (String) event.get("tool_call_id");
      if (type.equals("TOOL_CALL") && !pending.add(call))
        throw new IllegalStateException("Duplicate tool call");
      if (type.equals("TOOL_RESULT") && !pending.remove(call))
        throw new IllegalStateException("Unexpected tool result");
    }
    if (!pending.isEmpty()) throw new IllegalStateException("Unresolved tool calls");
    if (!current.isEmpty()) groups.add(group(current));
    return groups;
  }

  private Group group(List<Map<String, Object>> events) {
    return new Group(
        ((Number) events.getFirst().get("seq_no")).longValue(),
        ((Number) events.getLast().get("seq_no")).longValue(),
        List.copyOf(events));
  }

  private String readFingerprint(Group group) {
    var key = new StringBuilder();
    boolean read = false;
    for (var event : group.events()) {
      String type = event.get("event_type").toString();
      var payload = store.payload(event.get("payload_json").toString());
      if (type.equals("TOOL_CALL")) {
        if (!payload.path("tool").asText().equals("run_probe")) return null;
        key.append(payload);
        read = true;
      } else if (type.equals("TOOL_RESULT")) {
        if (!payload.path("status").asText().equals("SUCCEEDED")) return null;
        key.append(payload.path("output").asText());
      } else if (!type.equals("ASSISTANT_TEXT")) return null;
    }
    return read ? key.toString().replaceAll("\"llmCallId\"\\s*:\\s*\"[^\"]+\",?", "") : null;
  }

  private String render(List<Group> groups, int limit) {
    var text = new StringBuilder();
    for (var group : groups)
      for (var event : group.events()) {
        String payload = event.get("payload_json").toString();
        if (payload.length() > limit)
          payload =
              payload.substring(0, limit / 3)
                  + "\n[truncated, event "
                  + event.get("seq_no")
                  + "]\n"
                  + payload.substring(payload.length() - limit * 2 / 3);
        text.append(event.get("seq_no"))
            .append(" ")
            .append(event.get("event_type"))
            .append(" ")
            .append(payload)
            .append("\n");
      }
    return text.toString();
  }
}
