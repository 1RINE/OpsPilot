package com.opspilot.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.Api;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class AgentStore {
  final JdbcTemplate db;
  final ObjectMapper json;
  private final org.springframework.beans.factory.ObjectProvider<AgentPush> push;
  private final org.springframework.transaction.support.TransactionTemplate transactions;

  public AgentStore(
      JdbcTemplate db,
      ObjectMapper json,
      org.springframework.beans.factory.ObjectProvider<AgentPush> push) {
    this(db, json, push, null);
  }

  @org.springframework.beans.factory.annotation.Autowired
  public AgentStore(
      JdbcTemplate db,
      ObjectMapper json,
      org.springframework.beans.factory.ObjectProvider<AgentPush> push,
      org.springframework.transaction.support.TransactionTemplate transactions) {
    this.db = db;
    this.json = json;
    this.push = push;
    this.transactions = transactions;
  }

  public Map<String, Object> require(long owner, String id) {
    var rows =
        db.queryForList(
            "SELECT t.* FROM agent_task t JOIN sys_user u ON u.id=t.user_id WHERE t.id=? AND t.user_id=? AND u.status='ACTIVE'",
            id,
            owner);
    if (rows.isEmpty()) throw Api.missing("任务不存在");
    return rows.getFirst();
  }

  Map<String, Object> lock(String id) {
    return db.queryForMap("SELECT * FROM agent_task WHERE id=? FOR UPDATE", id);
  }

  public void append(String id, String type, String call, Object payload) {
    java.util.Objects.requireNonNull(transactions, "Transaction manager is required")
        .executeWithoutResult(transaction -> event(id, type, call, payload));
  }

  void event(String id, String type, String call, Object payload) {
    var task = lock(id);
    long seq = ((Number) task.get("last_seq_no")).longValue() + 1;
    db.update(
        "INSERT INTO agent_event(task_id,seq_no,event_type,tool_call_id,payload_json,step_no) VALUES(?,?,?,?,?,?)",
        id,
        seq,
        type,
        call,
        encode(payload),
        task.get("current_step"));
    if (payload instanceof Map<?, ?> map && map.get("llmCallId") != null) {
      db.update(
          "UPDATE agent_event SET llm_call_id=? WHERE task_id=? AND seq_no=?",
          map.get("llmCallId"),
          id,
          seq);
    }
    db.update("UPDATE agent_task SET last_seq_no=? WHERE id=?", seq, id);
    org.springframework.transaction.support.TransactionSynchronizationManager
        .registerSynchronization(
            new org.springframework.transaction.support.TransactionSynchronization() {
              @Override
              public void afterCommit() {
                Thread.startVirtualThread(() -> push.getObject().publish(id, seq));
              }
            });
  }

  void status(String id, String status) {
    db.update("UPDATE agent_task SET status=? WHERE id=?", status, id);
    event(id, "TASK_STATUS_CHANGED", null, Map.of("status", status));
  }

  public List<Map<String, Object>> events(long owner, String id, long after, int limit) {
    require(owner, id);
    return db.queryForList(
        """
                SELECT seq_no,event_type,tool_call_id,payload_json,created_at FROM agent_event
                WHERE task_id=? AND seq_no>? ORDER BY seq_no LIMIT ?
                """,
        id,
        Math.max(0, after),
        Math.clamp(limit, 1, 200));
  }

  List<Map<String, Object>> modelEvents(String id, long after) {
    return db.queryForList(
        """
        SELECT e.* FROM agent_event e WHERE e.task_id=? AND e.seq_no>?
        AND NOT EXISTS(SELECT 1 FROM agent_context_pruning p WHERE p.task_id=e.task_id
          AND e.seq_no BETWEEN p.first_seq AND p.last_seq) ORDER BY e.seq_no
        """,
        id,
        after);
  }

  com.fasterxml.jackson.databind.JsonNode payload(String value) {
    try {
      return json.readTree(value);
    } catch (java.io.IOException error) {
      throw new IllegalStateException("Invalid persisted event", error);
    }
  }

  String encode(Object value) {
    try {
      return json.writeValueAsString(value);
    } catch (JsonProcessingException error) {
      throw new IllegalStateException(error);
    }
  }
}
