package com.opspilot.agent;

import com.opspilot.auth.LlmSettingsService;
import com.opspilot.common.Api;
import com.opspilot.host.HostService;
import com.opspilot.host.ProbeExecutor;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class AgentService {
  private final AgentStore store;
  private final ToolRegistry registry;
  private final TaskConfiguration configuration;
  private final HostService hosts;
  private final ProbeExecutor probes;
  private final TransactionTemplate tx;
  private final DiagnosticModel model;
  private final RiskPolicyEngine risk;
  private final com.opspilot.host.AgentFileTools files;
  private final LlmSettingsService llmSettings;
  private final ExecutorService workers =
      new ThreadPoolExecutor(
          2,
          4,
          30,
          TimeUnit.SECONDS,
          new ArrayBlockingQueue<>(32),
          Thread.ofPlatform().name("agent-worker-", 0).factory(),
          new ThreadPoolExecutor.AbortPolicy());

  public AgentService(
      AgentStore store,
      HostService hosts,
      ProbeExecutor probes,
      TransactionTemplate tx,
      DiagnosticModel model,
      RiskPolicyEngine risk,
      com.opspilot.host.AgentFileTools files,
      ToolRegistry registry,
      TaskConfiguration configuration,
      LlmSettingsService llmSettings) {
    this.store = store;
    this.registry = registry;
    this.configuration = configuration;
    this.hosts = hosts;
    this.probes = probes;
    this.tx = tx;
    this.model = model;
    this.risk = risk;
    this.files = files;
    this.llmSettings = llmSettings;
  }

  public String create(long owner, long hostId, String goal, String probe) {
    return create(owner, hostId, goal, probe, null);
  }

  public String create(
      long owner, long hostId, String goal, String probe, TaskConfiguration.Options options) {
    boolean automatic = probe == null || probe.isBlank();
    if (!automatic && !ProbeExecutor.COMMANDS.containsKey(probe)) throw Api.badInput("未知探针");
    if (goal == null || goal.isBlank() || goal.length() > 4000)
      throw Api.badInput("请填写不超过 4000 字的诊断问题");
    var host = hosts.require(owner, hostId);
    String customModel = llmSettings.customModel(owner);
    var snapshot =
        configuration.snapshot(
            options,
            Map.of("id", hostId, "name", host.name(), "identity", probes.binding(owner, hostId)),
            risk.snapshot(),
            customModel == null ? List.of() : List.of(customModel),
            customModel);
    String id = UUID.randomUUID().toString();
    boolean hasModel = modelAvailable(owner);
    String policy = snapshot.get("approvalPolicy").toString();
    var quickRisk = automatic ? null : assessRisk("run_probe", probe);
    boolean quickNeedsApproval = quickRisk != null && requiresApproval(policy, quickRisk);
    tx.executeWithoutResult(
        transaction -> {
          store.db.update(
              """
                    INSERT INTO agent_task(id,user_id,host_id,title,user_goal,status,config_snapshot_json)
                    VALUES(?,?,?,?,?,'RUNNING',?)
                    """,
              id,
              owner,
              hostId,
              goal.substring(0, Math.min(goal.length(), 100)),
              goal,
              store.encode(snapshot));
          store.db.update(
              "UPDATE agent_task SET max_steps=? WHERE id=?", snapshot.get("maxSteps"), id);
          store.event(id, "USER_MESSAGE", null, Map.of("text", goal));
          if (automatic) {
            if (!hasModel) {
              store.event(
                  id,
                  "ASSISTANT_TEXT",
                  null,
                  Map.of(
                      "text",
                      "问题已保存。当前尚未配置 AI 模型，请点击右上角「设置」填写大模型 API 网址与 Key，再继续此对话。也可以选择快捷采集，手动审批查看现场数据。"));
              store.status(id, "WAITING_USER");
            }
            return;
          }
          String call = UUID.randomUUID().toString();
          String approval = UUID.randomUUID().toString();
          String binding = probes.binding(owner, hostId);
          store.event(id, "TOOL_CALL", call, Map.of("tool", "run_probe", "probeId", probe));
          store.db.update(
              """
                    INSERT INTO tool_approval(id,task_id,tool_call_id,probe_id,binding_json,status,reviewer_comment,expire_at)
                    VALUES(?,?,?,?,?,?,?,DATE_ADD(CURRENT_TIMESTAMP(6),INTERVAL 5 MINUTE))
                    """,
              approval,
              id,
              call,
              probe,
              binding,
              quickNeedsApproval ? "PENDING_APPROVAL" : "AUTO_APPROVED",
              quickNeedsApproval ? null : "AUTO_POLICY:" + policy);
          freezeApproval(approval, owner, hostId, "run_probe", quickRisk);
          store.db.update("UPDATE agent_task SET current_step=1 WHERE id=?", id);
          if (quickNeedsApproval) {
            store.event(
                id,
                "APPROVAL_REQUIRED",
                call,
                Map.of(
                    "approvalId",
                    approval,
                    "probeId",
                    probe,
                    "command",
                    ProbeExecutor.COMMANDS.get(probe),
                    "risk",
                    quickRisk.name()));
            store.status(id, "WAITING_APPROVAL");
          } else {
            store.db.update(
                "INSERT INTO tool_execution(tool_call_id,task_id,approval_id,status) VALUES(?,?,?,'READY')",
                call,
                id,
                approval);
          }
        });
    if ((automatic && hasModel) || (!automatic && !quickNeedsApproval)) dispatch(id);
    return id;
  }

  static boolean requiresApproval(String policy, RiskPolicyEngine.Level riskLevel) {
    return switch (policy == null ? "DEFAULT" : policy) {
      case "DEFAULT" -> riskLevel != RiskPolicyEngine.Level.LOW;
      case "TRUSTED" -> riskLevel == RiskPolicyEngine.Level.CRITICAL;
      default -> true;
    };
  }

  private RiskPolicyEngine.Level assessRisk(String toolName, String probeId) {
    return switch (toolName) {
      case "run_probe" -> risk.classify(ProbeExecutor.COMMANDS.getOrDefault(probeId, "")).level();
      case "read_remote_file" -> RiskPolicyEngine.Level.LOW;
      case "write_remote_file" -> RiskPolicyEngine.Level.HIGH;
      default -> RiskPolicyEngine.Level.HIGH;
    };
  }

  boolean modelAvailable(long owner) {
    return model.available() || llmSettings.hasCustomKey(owner);
  }

  public void message(long owner, String id, String text) {
    if (text == null || text.isBlank() || text.length() > 4000)
      throw Api.badInput("请填写不超过 4000 字的补充消息");
    tx.executeWithoutResult(
        transaction -> {
          store.require(owner, id);
          var task = store.lock(id);
          if (!Set.of("WAITING_USER", "COMPLETED", "INSUFFICIENT_EVIDENCE")
              .contains(task.get("status"))) throw Api.conflict("请等待当前分析或审批结束后再发送消息");
          if (!modelAvailable(owner)) throw Api.conflict("请先在「设置」中配置大模型 API 网址和 Key，再发送补充消息");
          if (((Number) task.get("current_step")).intValue()
              >= ((Number) task.get("max_steps")).intValue())
            throw Api.conflict("此任务已达到步数上限，请新建对话");
          store.event(id, "USER_MESSAGE", null, Map.of("text", text.strip()));
          store.status(id, "RUNNING");
        });
    dispatch(id);
  }

  private void freezeApproval(
      String approval, long owner, long host, String tool, RiskPolicyEngine.Level level) {
    var identity = probes.approvalIdentity(owner, host);
    String rule =
        switch (level) {
          case CRITICAL -> "critical-operation";
          case HIGH, MEDIUM ->
              tool.equals("write_remote_file") ? "configuration-write" : "elevated-operation";
          case LOW -> "approved-read-only-operation";
        };
    store.db.update(
        "UPDATE tool_approval SET risk_level=?,matched_rules_json=? WHERE id=?",
        level.name(),
        store.encode(List.of(rule)),
        approval);
    if (identity != null)
      store.db.update(
          """
        UPDATE tool_approval SET execution_username=?,target_hostname=?,target_port=?,host_fingerprint=?
        WHERE id=?
        """,
          identity.username(),
          identity.hostname(),
          identity.port(),
          identity.fingerprint(),
          approval);
  }

  public void updatePolicy(long owner, String id, String policy) {
    if (!Set.of("DEFAULT", "TRUSTED", "EVERY_REMOTE_CALL", "READ_ONLY").contains(policy)) {
      throw Api.badInput("无效的权限模式");
    }
    tx.executeWithoutResult(
        transaction -> {
          store.require(owner, id);
          var task = store.lock(id);
          if (Set.of("CANCELLED", "FAILED").contains(task.get("status"))) {
            throw Api.conflict("已结束的任务无法修改权限模式");
          }
          var node =
              (com.fasterxml.jackson.databind.node.ObjectNode)
                  store.payload(task.getOrDefault("config_snapshot_json", "{}").toString());
          node.put("approvalPolicy", policy);
          if (!"READ_ONLY".equals(policy)) {
            boolean hasWrite = false;
            for (var tool : node.path("tools")) {
              if ("write_remote_file".equals(tool.path("name").asText())) {
                hasWrite = true;
                break;
              }
            }
            if (!hasWrite) {
              node.set("tools", store.json.valueToTree(ToolRegistry.TOOLS));
            }
          }
          store.db.update(
              "UPDATE agent_task SET config_snapshot_json=? WHERE id=?", store.encode(node), id);
        });
  }

  public void decide(long owner, String approvalId, boolean approve, String reason) {
    decide(owner, approvalId, approve, reason, false);
  }

  public void decide(
      long owner,
      String approvalId,
      boolean approve,
      String reason,
      boolean continueAfterReject) {
    var decision =
        tx.execute(
            transaction -> {
              var approvals =
                  store.db.queryForList("SELECT * FROM tool_approval WHERE id=?", approvalId);
              if (approvals.isEmpty()) throw Api.missing("审批不存在");
              var approval = approvals.getFirst();
              String taskId = (String) approval.get("task_id");
              store.require(owner, taskId);
              var task = store.lock(taskId);
              if (!"WAITING_APPROVAL".equals(task.get("status"))) throw Api.conflict("任务当前不可审批");
              int count =
                  store.db.update(
                      """
                    UPDATE tool_approval SET status=?,reviewer_comment=?
                    WHERE id=? AND status='PENDING_APPROVAL' AND expire_at>CURRENT_TIMESTAMP(6)
                    """,
                      approve ? "APPROVED" : "REJECTED",
                      reason,
                      approvalId);
              if (count != 1) throw Api.conflict("审批已处理或过期");
              String call = (String) approval.get("tool_call_id");
              store.event(
                  taskId, "APPROVAL_RESOLVED", call, Map.of("approved", approve, "reason", reason));
              if (approve) {
                store.db.update(
                    """
                        INSERT INTO tool_execution(tool_call_id,task_id,approval_id,status) VALUES(?,?,?,'READY')
                        """,
                    call,
                    taskId,
                    approvalId);
                store.status(taskId, "RUNNING");
                return Map.entry(taskId, true);
              }
              store.event(
                  taskId,
                  "TOOL_RESULT",
                  call,
                  Map.of("status", "REJECTED_BY_USER", "reason", reason));
              resolveQueued(taskId, call);
              if (continueAfterReject && reason != null && !reason.isBlank()) {
                cancelQueued(taskId, "REJECTED_BY_USER");
                if (modelAvailable(owner)
                    && ((Number) task.get("current_step")).intValue()
                        < ((Number) task.get("max_steps")).intValue()) {
                  store.event(taskId, "USER_MESSAGE", null, Map.of("text", reason.strip()));
                  store.status(taskId, "RUNNING");
                  return Map.entry(taskId, true);
                }
                store.status(taskId, "WAITING_USER");
                return Map.entry(taskId, false);
              }
              store.status(taskId, "RUNNING");
              advanceQueued(taskId);
              if (hasReadyExecution(taskId)) {
                return Map.entry(taskId, true);
              }
              if ("RUNNING".equals(store.lock(taskId).get("status"))) {
                store.status(taskId, "WAITING_USER");
              }
              return Map.entry(taskId, false);
            });
    if (decision != null && decision.getValue()) dispatch(decision.getKey());
  }

  private boolean hasReadyExecution(String id) {
    Integer count =
        store.db.queryForObject(
            "SELECT COUNT(*) FROM tool_execution WHERE task_id=? AND status='READY'",
            Integer.class,
            id);
    return count != null && count > 0;
  }

  public void cancel(long owner, String id) {
    tx.executeWithoutResult(
        transaction -> {
          store.require(owner, id);
          var task = store.lock(id);
          if (Set.of("COMPLETED", "CANCELLED", "FAILED").contains(task.get("status"))) return;
          var pending =
              store.db.queryForList(
                  "SELECT tool_call_id FROM tool_approval WHERE task_id=? AND status='PENDING_APPROVAL'",
                  id);
          store.db.update(
              "UPDATE tool_approval SET status='REJECTED' WHERE task_id=? AND status='PENDING_APPROVAL'",
              id);
          for (var approval : pending) {
            store.event(
                id,
                "TOOL_RESULT",
                approval.get("tool_call_id").toString(),
                Map.of("status", "CANCELLED"));
          }
          store.db.update(
              "UPDATE agent_tool_call SET status='RESOLVED' WHERE task_id=? AND status='WAITING'",
              id);
          cancelQueued(id, "CANCELLED");
          store.status(id, "CANCELLED");
        });
  }

  public void reconcile(long owner, String id, String observation) {
    if (observation == null || observation.isBlank()) throw Api.badInput("请填写人工核对事实");
    tx.executeWithoutResult(
        transaction -> {
          store.require(owner, id);
          var task = store.lock(id);
          if (!"NEEDS_RECONCILIATION".equals(task.get("status"))) throw Api.conflict("任务无需人工核对");
          store.event(
              id,
              "SYSTEM_NOTICE",
              null,
              Map.of(
                  "observation",
                  observation,
                  "reviewer",
                  owner,
                  "recordedAt",
                  Instant.now().toString()));
          store.status(id, "WAITING_USER");
        });
  }

  public void resume(long owner, String id) {
    tx.executeWithoutResult(
        transaction -> {
          store.require(owner, id);
          var task = store.lock(id);
          if (!"WAITING_USER".equals(task.get("status"))) throw Api.conflict("任务无法继续");
          var ready =
              store.db.queryForObject(
                  "SELECT COUNT(*) FROM tool_execution WHERE task_id=? AND status='READY'",
                  Integer.class,
                  id);
          long queued =
              store.db.queryForObject(
                  "SELECT COUNT(*) FROM agent_tool_call WHERE task_id=? AND status='QUEUED'",
                  Long.class,
                  id);
          if ((ready == null || ready == 0) && queued == 0 && !modelAvailable(owner))
            throw Api.conflict("请在右上角「设置」中配置大模型后再继续诊断");
          store.status(id, "RUNNING");
          if (queued > 0) advanceQueued(id);
        });
    dispatch(id);
  }

  private void dispatch(String id) {
    try {
      workers.execute(
          () -> {
            try {
              execute(id);
            } catch (RuntimeException error) {
              executionFailure(id);
            }
          });
    } catch (RejectedExecutionException error) {
      tx.executeWithoutResult(
          transaction -> {
            var task = store.lock(id);
            if ("RUNNING".equals(task.get("status"))) store.status(id, "WAITING_USER");
          });
    }
  }

  private void executionFailure(String id) {
    tx.executeWithoutResult(
        transaction -> {
          var task = store.lock(id);
          var rows =
              store.db.queryForList(
                  "SELECT tool_call_id,status FROM tool_execution WHERE task_id=? AND status IN ('READY','DISPATCHING')",
                  id);
          boolean unknown = false;
          for (var row : rows) {
            String call = row.get("tool_call_id").toString();
            String status = row.get("status").equals("DISPATCHING") ? "UNKNOWN" : "POLICY_DENIED";
            unknown |= status.equals("UNKNOWN");
            store.db.update(
                "UPDATE tool_execution SET status=?,result_json=? WHERE tool_call_id=?",
                status,
                store.encode(Map.of("status", status)),
                call);
            store.event(id, "TOOL_RESULT", call, Map.of("status", status));
            resolveQueued(id, call);
          }
          if (!"CANCELLED".equals(task.get("status"))) {
            cancelQueued(id, "POLICY_DENIED");
            store.status(id, unknown ? "NEEDS_RECONCILIATION" : "WAITING_USER");
          }
        });
  }

  private void execute(String id) {
    Map<String, Object> claimed =
        tx.execute(
            transaction -> {
              var task = store.lock(id);
              if (!"RUNNING".equals(task.get("status"))) return null;
              var rows =
                  store.db.queryForList(
                      """
                    SELECT e.tool_call_id,a.probe_id,a.binding_json,a.args_json,a.tool_version FROM tool_execution e
                    JOIN tool_approval a ON a.id=e.approval_id
                    WHERE e.task_id=? AND e.status='READY' AND a.status IN ('APPROVED','AUTO_APPROVED')
                    """,
                      id);
              if (rows.isEmpty()) return null;
              var call = new HashMap<>(rows.getFirst());
              long owner = ((Number) task.get("user_id")).longValue();
              long host = ((Number) task.get("host_id")).longValue();
              if (!ToolRegistry.VERSION.equals(call.get("tool_version"))
                  || !probes.binding(owner, host).equals(call.get("binding_json"))) {
                String callId = call.get("tool_call_id").toString();
                store.db.update(
                    "UPDATE tool_execution SET status='CONFIG_CHANGED' WHERE tool_call_id=?",
                    callId);
                store.event(
                    id,
                    "TOOL_RESULT",
                    callId,
                    Map.of("status", "CONFIG_CHANGED", "message", "主机身份变化，未发送操作"));
                resolveQueued(id, callId);
                cancelQueued(id, "CONFIG_CHANGED");
                store.status(id, "WAITING_USER");
                return null;
              }
              store.db.update(
                  "UPDATE tool_execution SET status='DISPATCHING' WHERE tool_call_id=? AND status='READY'",
                  call.get("tool_call_id"));
              call.put("owner", owner);
              call.put("host", host);
              return call;
            });
    if (claimed == null) {
      Long owner =
          store.db.queryForObject("SELECT user_id FROM agent_task WHERE id=?", Long.class, id);
      if (owner != null && modelAvailable(owner)) nextStep(id);
      return;
    }
    long owner = (long) claimed.get("owner");
    Object result = executeClaimed(claimed);
    String resultStatus = store.json.valueToTree(result).path("status").asText();
    boolean hasModel = modelAvailable(owner);
    boolean hasMoreReady =
        Boolean.TRUE.equals(
            tx.execute(
                transaction -> {
                  var task = store.lock(id);
                  String call = (String) claimed.get("tool_call_id");
                  store.db.update(
                      "UPDATE tool_execution SET status=?,result_json=? WHERE tool_call_id=?",
                      resultStatus,
                      store.encode(result),
                      call);
                  store.event(id, "TOOL_RESULT", call, result);
                  resolveQueued(id, call);
                  if ("CANCELLED".equals(task.get("status"))) return false;
                  if ("UNKNOWN".equals(resultStatus)) {
                    store.status(id, "NEEDS_RECONCILIATION");
                    return false;
                  }
                  advanceQueued(id);
                  if (hasReadyExecution(id)) return true;
                  if ("RUNNING".equals(store.lock(id).get("status")) && !hasModel) {
                    store.event(
                        id,
                        "ASSISTANT_TEXT",
                        null,
                        Map.of(
                            "text",
                            "已保存探针证据。请在右上角「设置」中配置大模型 API 网址和 Key 后继续 AI 诊断。"));
                    store.status(id, "WAITING_USER");
                  }
                  return false;
                }));
    if (hasMoreReady) dispatch(id);
    else if (hasModel) nextStep(id);
  }

  private Object executeClaimed(Map<String, Object> claimed) {
    try {
      String tool = (String) claimed.get("probe_id");
      return com.opspilot.host.AgentFileTools.supported(tool)
          ? files.execute(
              (long) claimed.get("owner"),
              (long) claimed.get("host"),
              tool,
              (String) claimed.get("args_json"),
              (String) claimed.get("binding_json"))
          : probes.execute(
              (long) claimed.get("owner"),
              (long) claimed.get("host"),
              tool,
              (String) claimed.get("binding_json"));
    } catch (RuntimeException error) {
      return Map.of("status", "UNKNOWN", "message", "执行未获得可信结果，请人工核对");
    }
  }

  private void resolveQueued(String id, String call) {
    store.db.update(
        "UPDATE agent_tool_call SET status='RESOLVED' WHERE task_id=? AND tool_call_id=?",
        id,
        call);
  }

  private void cancelQueued(String id, String reason) {
    var queued =
        store.db.queryForList(
            "SELECT tool_call_id FROM agent_tool_call WHERE task_id=? AND status='QUEUED' ORDER BY position_no",
            id);
    for (var call : queued) {
      String callId = call.get("tool_call_id").toString();
      store.event(id, "TOOL_RESULT", callId, Map.of("status", reason));
      resolveQueued(id, callId);
    }
  }

  private void advanceQueued(String id) {
    var task = store.lock(id);
    if (Set.of("CANCELLED", "NEEDS_RECONCILIATION").contains(task.get("status"))) return;
    var queued =
        store.db.queryForList(
            "SELECT * FROM agent_tool_call WHERE task_id=? AND status='QUEUED' ORDER BY position_no",
            id);
    for (var call : queued) {
      String callId = call.get("tool_call_id").toString();
      String name = call.get("tool_name").toString();
      String arguments = call.get("args_json").toString();
      com.fasterxml.jackson.databind.JsonNode args;
      try {
        args = registry.validate(name, arguments);
      } catch (RuntimeException invalid) {
        store.event(id, "TOOL_RESULT", callId, Map.of("status", "INVALID_ARGUMENTS"));
        resolveQueued(id, callId);
        continue;
      }
      if (registry.require(name).remote()) {
        var config = store.payload(task.get("config_snapshot_json").toString());
        String policy = config.path("approvalPolicy").asText("DEFAULT");
        if (name.equals("write_remote_file") && policy.equals("READ_ONLY")) {
          store.event(id, "TOOL_RESULT", callId, Map.of("status", "POLICY_DENIED"));
          resolveQueued(id, callId);
          continue;
        }
        String probe = name.equals("run_probe") ? args.path("probeId").asText() : name;
        var level = assessRisk(name, probe);
        boolean needsApproval = requiresApproval(policy, level);
        long refused =
            name.equals("write_remote_file")
                ? store.db.queryForObject(
                    "SELECT COUNT(*) FROM tool_approval WHERE task_id=? AND probe_id=? AND status='REJECTED' AND args_json=?",
                    Long.class,
                    id,
                    probe,
                    arguments)
                : (needsApproval
                    ? store.db.queryForObject(
                        name.equals("run_probe")
                            ? "SELECT COUNT(*) FROM tool_approval WHERE task_id=? AND probe_id=? AND status='REJECTED'"
                            : """
                                SELECT COUNT(*) FROM tool_approval WHERE task_id=? AND probe_id=? AND status='REJECTED'
                                AND JSON_UNQUOTE(JSON_EXTRACT(args_json,'$.path'))=?
                                """,
                        Long.class,
                        name.equals("run_probe")
                            ? new Object[] {id, probe}
                            : new Object[] {id, probe, args.path("path").asText()})
                    : 0L);
        if (refused > 0) {
          store.event(
              id, "TOOL_RESULT", callId, Map.of("status", "REJECTED_BY_USER", "reason", "此操作已被拒绝"));
          resolveQueued(id, callId);
          continue;
        }
        long owner = ((Number) task.get("user_id")).longValue(),
            host = ((Number) task.get("host_id")).longValue();
        String approval = UUID.randomUUID().toString();
        store.db.update(
            """
          INSERT INTO tool_approval(id,task_id,tool_call_id,probe_id,binding_json,args_json,status,reviewer_comment,expire_at)
          VALUES(?,?,?,?,?,?,?,?,DATE_ADD(CURRENT_TIMESTAMP(6),INTERVAL 5 MINUTE))
          """,
            approval,
            id,
            callId,
            probe,
            probes.binding(owner, host),
            arguments,
            needsApproval ? "PENDING_APPROVAL" : "AUTO_APPROVED",
            needsApproval ? null : "AUTO_POLICY:" + policy);
        freezeApproval(approval, owner, host, name, level);
        store.db.update(
            "UPDATE agent_tool_call SET status='WAITING' WHERE task_id=? AND tool_call_id=?",
            id,
            callId);
        if (!needsApproval) {
          store.db.update(
              "INSERT INTO tool_execution(tool_call_id,task_id,approval_id,status) VALUES(?,?,?,'READY')",
              callId,
              id,
              approval);
          return;
        }
        store.event(
            id,
            "APPROVAL_REQUIRED",
            callId,
            Map.of(
                "approvalId",
                approval,
                "tool",
                name,
                "arguments",
                arguments,
                "risk",
                level.name()));
        store.status(id, "WAITING_APPROVAL");
        return;
      }
      resolveQueued(id, callId);
      if (name.equals("get_host_snapshot")) {
        var snapshot =
            hosts.cachedSnapshot(
                ((Number) task.get("user_id")).longValue(),
                ((Number) task.get("host_id")).longValue());
        store.event(
            id,
            "TOOL_RESULT",
            callId,
            snapshot == null
                ? Map.of("status", "NOT_SAMPLED", "cached", true)
                : Map.of(
                    "status",
                    "SUCCEEDED",
                    "cached",
                    true,
                    "sampledAt",
                    snapshot.sampledAt().toString(),
                    "snapshot",
                    snapshot));
        continue;
      }
      if (name.equals("finish_task")) {
        var evidence =
            store.db.queryForList(
                "SELECT payload_json FROM agent_event WHERE task_id=? AND seq_no=? AND event_type='TOOL_RESULT'",
                id,
                args.path("evidenceSeq").longValue());
        boolean valid =
            !evidence.isEmpty()
                && "SUCCEEDED"
                    .equals(
                        store
                            .payload(evidence.getFirst().get("payload_json").toString())
                            .path("status")
                            .asText());
        boolean last = call == queued.getLast();
        store.event(
            id,
            "TOOL_RESULT",
            callId,
            Map.of(
                "status",
                valid && last ? "COMPLETED" : "INSUFFICIENT_EVIDENCE",
                "text",
                args.path("text").asText(),
                "evidenceSeq",
                args.path("evidenceSeq").longValue()));
        if (last) {
          store.status(id, valid ? "COMPLETED" : "INSUFFICIENT_EVIDENCE");
          return;
        }
      } else {
        store.event(
            id,
            "TOOL_RESULT",
            callId,
            Map.of("status", "WAITING_USER", "text", args.path("text").asText()));
        cancelQueued(id, "WAITING_USER");
        store.status(id, "WAITING_USER");
        return;
      }
    }
  }

  private String toolName(DiagnosticModel.Decision decision) {
    return switch (decision.action()) {
      case "probe" -> "run_probe";
      case "finish" -> "finish_task";
      case "ask" -> "ask_user";
      default -> decision.action();
    };
  }

  private String arguments(DiagnosticModel.Decision decision) {
    if (!decision.arguments().equals("{}")) return decision.arguments();
    return switch (decision.action()) {
      case "probe" -> store.encode(Map.of("probeId", decision.probeId()));
      case "finish" ->
          store.encode(Map.of("text", decision.text(), "evidenceSeq", decision.evidenceSeq()));
      case "get_host_snapshot" -> "{}";
      default -> store.encode(Map.of("text", decision.text()));
    };
  }

  private void nextStep(String id) {
    var task =
        tx.execute(
            transaction -> {
              var current = store.lock(id);
              if (!"RUNNING".equals(current.get("status"))
                  || Boolean.TRUE.equals(current.get("model_claimed"))) return null;
              long pending =
                  store.db.queryForObject(
                      "SELECT COUNT(*) FROM agent_tool_call WHERE task_id=? AND status<>'RESOLVED'",
                      Long.class,
                      id);
              if (pending > 0) return null;
              if (((Number) current.get("current_step")).intValue()
                  >= ((Number) current.get("max_steps")).intValue()) {
                store.status(id, "MAX_STEPS_REACHED");
                return null;
              }
              store.db.update("UPDATE agent_task SET model_claimed=TRUE WHERE id=?", id);
              return current;
            });
    if (task == null) return;
    try {
      var first = model.next(task);
      tx.executeWithoutResult(
          transaction -> {
            var current = store.lock(id);
            store.db.update(
                "UPDATE agent_task SET model_claimed=FALSE,current_step=current_step+1 WHERE id=?",
                id);
            var decisions = new ArrayList<DiagnosticModel.Decision>();
            decisions.add(first);
            decisions.addAll(first.following());
            int position = 0;
            if (!first.thinking().isBlank()) {
              store.event(
                  id,
                  "ASSISTANT_THINKING",
                  null,
                  Map.of("text", first.thinking(), "llmCallId", first.callId()));
            }
            if (!first.text().isBlank()) {
              store.event(
                  id,
                  "ASSISTANT_TEXT",
                  null,
                  Map.of("text", first.text(), "llmCallId", first.callId()));
            }
            for (var decision : decisions) {
              String name = toolName(decision),
                  call = decision.toolCallId(),
                  args = arguments(decision);
              store.db.update(
                  """
            INSERT INTO agent_tool_call(task_id,tool_call_id,llm_call_id,position_no,tool_name,args_json,status)
            VALUES(?,?,?,?,?,?,'QUEUED')
            """,
                  id,
                  call,
                  decision.callId(),
                  position++,
                  name,
                  args);
              store.event(
                  id,
                  "TOOL_CALL",
                  call,
                  Map.of("tool", name, "arguments", args, "llmCallId", decision.callId()));
            }
            if ("CANCELLED".equals(current.get("status"))) cancelQueued(id, "CANCELLED");
            else advanceQueued(id);
          });
      model.clearStream(id, first.callId(), false);
      if ("RUNNING"
          .equals(
              store.db.queryForObject(
                  "SELECT status FROM agent_task WHERE id=?", String.class, id))) dispatch(id);
    } catch (Exception error) {
      model.clearStream(id, null, true);
      org.slf4j.LoggerFactory.getLogger(AgentService.class)
          .warn(
              "Agent step {} failed: {} at {}",
              id,
              error.getClass().getSimpleName(),
              error.getStackTrace().length == 0 ? "unknown" : error.getStackTrace()[0]);
      tx.executeWithoutResult(
          transaction -> {
            var current = store.lock(id);
            store.db.update("UPDATE agent_task SET model_claimed=FALSE WHERE id=?", id);
            if ("RUNNING".equals(current.get("status"))) {
              store.event(id, "ERROR", null, Map.of("message", "模型请求失败或上下文预算耗尽，请核对配置与任务证据"));
              store.status(
                  id,
                  error instanceof ContextBudgetExceeded
                      ? "INSUFFICIENT_EVIDENCE"
                      : "WAITING_USER");
            }
          });
    }
  }

  @Scheduled(fixedDelay = 10000)
  void expire() {
    var rows =
        store.db.queryForList(
            "SELECT id,task_id,tool_call_id FROM tool_approval WHERE status='PENDING_APPROVAL' AND expire_at<=CURRENT_TIMESTAMP(6)");
    for (var approval : rows)
      tx.executeWithoutResult(
          transaction -> {
            String id = (String) approval.get("task_id");
            var task = store.lock(id);
            int count =
                store.db.update(
                    "UPDATE tool_approval SET status='TIMED_OUT' WHERE id=? AND status='PENDING_APPROVAL' AND expire_at<=CURRENT_TIMESTAMP(6)",
                    approval.get("id"));
            if (count == 1) {
              store.event(
                  id,
                  "TOOL_RESULT",
                  (String) approval.get("tool_call_id"),
                  Map.of("status", "TIMED_OUT"));
              resolveQueued(id, (String) approval.get("tool_call_id"));
              cancelQueued(id, "APPROVAL_TIMED_OUT");
              if ("WAITING_APPROVAL".equals(task.get("status"))) store.status(id, "WAITING_USER");
            }
          });
  }

  @EventListener(ApplicationReadyEvent.class)
  void recover() {
    tx.executeWithoutResult(
        transaction -> {
          store.db.update("UPDATE tool_execution SET status='UNKNOWN' WHERE status='DISPATCHING'");
          store.db.update("UPDATE agent_task SET model_claimed=FALSE");
          var tasks = store.db.queryForList("SELECT id FROM agent_task WHERE status='RUNNING'");
          for (var task : tasks) {
            String id = (String) task.get("id");
            var count =
                store.db.queryForObject(
                    "SELECT COUNT(*) FROM tool_execution WHERE task_id=? AND status='UNKNOWN'",
                    Integer.class,
                    id);
            if (count != null && count > 0) {
              var unresolved =
                  store.db.queryForList(
                      """
                        SELECT e.tool_call_id FROM tool_execution e WHERE e.task_id=? AND e.status='UNKNOWN'
                        AND NOT EXISTS (SELECT 1 FROM agent_event a WHERE a.task_id=e.task_id
                        AND a.tool_call_id=e.tool_call_id AND a.event_type='TOOL_RESULT')
                        """,
                      id);
              for (var call : unresolved) {
                resolveQueued(id, call.get("tool_call_id").toString());
                store.event(
                    id,
                    "TOOL_RESULT",
                    call.get("tool_call_id").toString(),
                    Map.of("status", "UNKNOWN", "message", "服务重启，远端结果待核对"));
              }
            }
            store.status(id, count != null && count > 0 ? "NEEDS_RECONCILIATION" : "WAITING_USER");
          }
        });
  }

  @PreDestroy
  void shutdown() {
    workers.shutdown();
  }
}
