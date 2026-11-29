package com.opspilot.agent;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.opspilot.host.HostService;
import com.opspilot.host.ProbeExecutor;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
@EnabledIfEnvironmentVariable(named = "OPSPILOT_INTEGRATION", matches = "true")
class AgentIntegrationTest {
  @Autowired AgentService service;
  @Autowired AgentStore store;
  @Autowired HostService hosts;
  @Autowired JdbcTemplate db;
  @Autowired ContextAssembler contexts;
  @Autowired MessageReconstructor messages;
  @Autowired org.springframework.transaction.support.TransactionTemplate tx;
  @MockBean ProbeExecutor probes;
  @MockBean DiagnosticModel model;
  @MockBean com.opspilot.auth.LlmSettingsService llmSettings;
  @SpyBean com.opspilot.host.AgentFileTools files;
  long host;

  @BeforeEach
  void setup() {
    when(model.available()).thenReturn(false);
    when(model.modelName()).thenReturn("test");
    when(llmSettings.hasCustomKey(anyLong())).thenReturn(false);
    when(llmSettings.customModel(anyLong())).thenReturn(null);
    when(probes.binding(anyLong(), anyLong())).thenReturn("frozen-test-binding");
    when(probes.execute(anyLong(), anyLong(), anyString(), anyString()))
        .thenReturn(new ProbeExecutor.Result("SUCCEEDED", "evidence", 0, Instant.now(), false));
    doReturn(
            Map.of(
                "status",
                "SUCCEEDED",
                "path",
                "/etc/nginx/nginx.conf",
                "digest",
                "a".repeat(64),
                "content",
                "server {}",
                "sampledAt",
                Instant.now().toString()))
        .when(files)
        .execute(anyLong(), anyLong(), anyString(), anyString(), anyString());
    host =
        hosts
            .create(
                1,
                new HostService.HostInput(
                    "fixture",
                    "127.0.0.1",
                    22,
                    "ops",
                    com.opspilot.host.SshHost.AuthType.PASSWORD,
                    "SHA256:" + "A".repeat(43),
                    "secret",
                    null))
            .id();
  }

  @AfterEach
  void cleanup() {
    tx.executeWithoutResult(
        transaction -> {
          var tasks =
              db.queryForList("SELECT id FROM agent_task WHERE host_id=?", String.class, host);
          for (String task : tasks) {
            for (String table :
                List.of(
                    "agent_tool_call",
                    "agent_context_pruning",
                    "agent_checkpoint",
                    "llm_token_usage",
                    "agent_event",
                    "tool_execution",
                    "tool_approval")) {
              db.update("DELETE FROM " + table + " WHERE task_id=?", task);
            }
            db.update("DELETE FROM agent_task WHERE id=?", task);
          }
          db.update("DELETE FROM ssh_host WHERE id=?", host);
        });
  }

  String create() {
    return service.create(
        1,
        host,
        "test diagnosis",
        "disk_usage",
        new TaskConfiguration.Options(null, null, null, null, null, "EVERY_REMOTE_CALL"));
  }

  String approval(String task) {
    return db.queryForObject("SELECT id FROM tool_approval WHERE task_id=?", String.class, task);
  }

  @Test
  void naturalLanguageStartDoesNotForceAProbeOrPretendTheModelIsConfigured() {
    String task = service.create(1, host, "网站偶尔返回 502，先帮我分析可能原因", null);
    assertThat(store.require(1, task).get("status")).isEqualTo("WAITING_USER");
    assertThat(
            db.queryForObject(
                "SELECT COUNT(*) FROM tool_approval WHERE task_id=?", Integer.class, task))
        .isZero();
    verify(probes, never()).execute(anyLong(), anyLong(), anyString(), anyString());
    assertThat(store.events(1, task, 0, 200))
        .anySatisfy(
            event -> {
              assertThat(event.get("event_type")).isEqualTo("USER_MESSAGE");
              assertThat(event.get("payload_json").toString()).contains("502");
            });
  }

  @Test
  void naturalLanguageConversationReachesModelAndKeepsFollowUpInHistory() throws Exception {
    when(model.available()).thenReturn(true);
    when(model.next(anyMap()))
        .thenAnswer(
            invocation ->
                new DiagnosticModel.Decision(
                    "ask", "", "请提供故障出现的时间和错误日志。", 0, 0, 0, UUID.randomUUID().toString()));
    String task = service.create(1, host, "网站偶尔 502", "");
    awaitWaiting(task);
    assertThat(
            db.queryForObject(
                "SELECT COUNT(*) FROM tool_approval WHERE task_id=?", Integer.class, task))
        .isZero();
    service.message(1, task, "今天下午开始，错误日志显示 upstream timed out");
    awaitWaiting(task);
    verify(model, times(2)).next(anyMap());
    assertThat(
            messages.reconstruct(task).stream()
                .map(org.springframework.ai.chat.messages.Message::getText)
                .toList())
        .anyMatch(text -> text.contains("upstream timed out"));
    assertThatThrownBy(() -> service.message(999, task, "other user"))
        .isInstanceOf(com.opspilot.common.Api.Problem.class);
    service.cancel(1, task);
    assertThatThrownBy(() -> service.message(1, task, "cancelled"))
        .isInstanceOf(com.opspilot.common.Api.Problem.class);
  }

  @Test
  void persistsAssistantThinkingEventWithoutPollutingReconstructedMessages() throws Exception {
    when(model.available()).thenReturn(true);
    String callId = UUID.randomUUID().toString();
    when(model.next(anyMap()))
        .thenReturn(
            new DiagnosticModel.Decision(
                "ask",
                "",
                "",
                0,
                10,
                5,
                callId,
                "{\"text\":\"你好！有什么我可以帮你的吗？\"}",
                "toolu_greeting",
                List.of(),
                "用户只是在打招呼，无需调用探测工具。"));
    String task = service.create(1, host, "你好", "");
    awaitWaiting(task);
    var events = store.events(1, task, 0, 200);
    var thinkingIndex = -1;
    var toolCallIndex = -1;
    for (int i = 0; i < events.size(); i++) {
      String type = events.get(i).get("event_type").toString();
      if ("ASSISTANT_THINKING".equals(type)) thinkingIndex = i;
      if ("TOOL_CALL".equals(type)) toolCallIndex = i;
    }
    assertThat(thinkingIndex).isGreaterThan(0);
    assertThat(toolCallIndex).isGreaterThan(thinkingIndex);
    assertThat(events.get(thinkingIndex).get("payload_json").toString())
        .contains("用户只是在打招呼，无需调用探测工具。");
    assertThat(events).noneMatch(event -> "ASSISTANT_TEXT".equals(event.get("event_type")));
    var reconstructed = messages.reconstruct(task);
    AnthropicMessageValidator.validate(reconstructed);
    assertThat(
            reconstructed.stream()
                .map(org.springframework.ai.chat.messages.Message::getText)
                .filter(Objects::nonNull)
                .toList())
        .noneMatch(text -> text.contains("用户只是在打招呼，无需调用探测工具。"));
  }

  @Test
  void followUpCannotBypassPendingApprovalOrMissingModel() {
    String task = create();
    when(model.available()).thenReturn(true);
    assertThatThrownBy(() -> service.message(1, task, "继续"))
        .isInstanceOf(com.opspilot.common.Api.Problem.class);
    service.decide(1, approval(task), false, "不采集");
    when(model.available()).thenReturn(false);
    assertThatThrownBy(() -> service.message(1, task, "继续"))
        .isInstanceOf(com.opspilot.common.Api.Problem.class);
    assertThat(
            db.queryForObject(
                "SELECT COUNT(*) FROM agent_event WHERE task_id=? AND event_type='USER_MESSAGE'",
                Integer.class,
                task))
        .isEqualTo(1);
  }

  void awaitWaiting(String task) throws Exception {
    awaitStatus(task, "WAITING_USER");
  }

  void awaitStatus(String task, String expected) throws Exception {
    for (int attempt = 0; attempt < 200; attempt++) {
      if (expected.equals(store.require(1, task).get("status"))) return;
      Thread.sleep(20);
    }
    fail("Task did not reach " + expected);
  }

  @Test
  void defaultPolicyAutoExecutesMultipleReadOnlyProbesAndGatesWrites() throws Exception {
    when(model.available()).thenReturn(true);
    var rounds = new java.util.concurrent.atomic.AtomicInteger();
    String callId = UUID.randomUUID().toString();
    when(model.next(anyMap()))
        .thenAnswer(
            invocation -> {
              int round = rounds.getAndIncrement();
              if (round == 0) {
                var second =
                    new DiagnosticModel.Decision(
                        "probe",
                        "load",
                        "",
                        0,
                        10,
                        5,
                        callId,
                        "{\"probeId\":\"load\"}",
                        "toolu_load",
                        List.of());
                return new DiagnosticModel.Decision(
                    "probe",
                    "memory",
                    "",
                    0,
                    10,
                    5,
                    callId,
                    "{\"probeId\":\"memory\"}",
                    "toolu_mem",
                    List.of(second));
              }
              if (round == 1) {
                return new DiagnosticModel.Decision(
                    "write_remote_file",
                    "",
                    "",
                    0,
                    10,
                    5,
                    UUID.randomUUID().toString(),
                    "{\"path\":\"/etc/nginx/nginx.conf\",\"content\":\"worker_processes 2;\",\"expectedDigest\":\""
                        + "a".repeat(64)
                        + "\"}",
                    "toolu_write",
                    List.of());
              }
              return new DiagnosticModel.Decision(
                  "ask", "", "已完成配置修改。", 0, 10, 5, UUID.randomUUID().toString());
            });
    String task =
        service.create(
            1,
            host,
            "帮我检查内存和负载",
            "",
            new TaskConfiguration.Options(null, null, null, null, null, "DEFAULT"));
    awaitStatus(task, "WAITING_APPROVAL");
    verify(probes, times(2)).execute(anyLong(), anyLong(), anyString(), anyString());
    assertThat(
            db.queryForObject(
                "SELECT COUNT(*) FROM tool_approval WHERE task_id=? AND status='AUTO_APPROVED'",
                Integer.class,
                task))
        .isEqualTo(2);
    assertThat(
            db.queryForObject(
                "SELECT risk_level FROM tool_approval WHERE task_id=? AND status='PENDING_APPROVAL'",
                String.class,
                task))
        .isEqualTo("HIGH");
    String pendingApprovalId =
        db.queryForObject(
            "SELECT id FROM tool_approval WHERE task_id=? AND status='PENDING_APPROVAL'",
            String.class,
            task);
    service.decide(1, pendingApprovalId, true, "");
    awaitWaiting(task);
    verify(files, times(1))
        .execute(anyLong(), anyLong(), eq("write_remote_file"), anyString(), anyString());
    AnthropicMessageValidator.validate(messages.reconstruct(task));
  }

  @Test
  void trustedPolicyAutoExecutesNonCriticalWritesAndGatesCritical() throws Exception {
    assertThat(AgentService.requiresApproval("DEFAULT", RiskPolicyEngine.Level.LOW)).isFalse();
    assertThat(AgentService.requiresApproval("DEFAULT", RiskPolicyEngine.Level.HIGH)).isTrue();
    assertThat(AgentService.requiresApproval("TRUSTED", RiskPolicyEngine.Level.HIGH)).isFalse();
    assertThat(AgentService.requiresApproval("TRUSTED", RiskPolicyEngine.Level.CRITICAL)).isTrue();

    when(model.available()).thenReturn(true);
    var rounds = new java.util.concurrent.atomic.AtomicInteger();
    when(model.next(anyMap()))
        .thenAnswer(
            invocation -> {
              if (rounds.getAndIncrement() == 0) {
                return new DiagnosticModel.Decision(
                    "write_remote_file",
                    "",
                    "",
                    0,
                    10,
                    5,
                    UUID.randomUUID().toString(),
                    "{\"path\":\"/etc/nginx/nginx.conf\",\"content\":\"worker_processes 2;\",\"expectedDigest\":\""
                        + "a".repeat(64)
                        + "\"}",
                    "toolu_trusted_write",
                    List.of());
              }
              return new DiagnosticModel.Decision(
                  "ask", "", "已写入并完成调整。", 0, 10, 5, UUID.randomUUID().toString());
            });
    String task =
        service.create(
            1,
            host,
            "帮我修改 nginx",
            "",
            new TaskConfiguration.Options(null, null, null, null, null, "TRUSTED"));
    awaitWaiting(task);
    verify(files, times(1))
        .execute(anyLong(), anyLong(), eq("write_remote_file"), anyString(), anyString());
    assertThat(
            db.queryForObject(
                "SELECT COUNT(*) FROM tool_approval WHERE task_id=? AND status='AUTO_APPROVED'",
                Integer.class,
                task))
        .isEqualTo(1);
    assertThat(
            db.queryForObject(
                "SELECT COUNT(*) FROM tool_approval WHERE task_id=? AND status='PENDING_APPROVAL'",
                Integer.class,
                task))
        .isZero();
  }

  @Test
  void rejectWithContinueRedirectsConversationAndKeepsValidToolPairing() throws Exception {
    when(model.available()).thenReturn(true);
    var rounds = new java.util.concurrent.atomic.AtomicInteger();
    when(model.next(anyMap()))
        .thenAnswer(
            invocation -> {
              if (rounds.getAndIncrement() == 0) {
                return new DiagnosticModel.Decision(
                    "write_remote_file",
                    "",
                    "",
                    0,
                    10,
                    5,
                    UUID.randomUUID().toString(),
                    "{\"path\":\"/etc/nginx/nginx.conf\",\"content\":\"worker_processes 2;\",\"expectedDigest\":\""
                        + "a".repeat(64)
                        + "\"}",
                    "toolu_write_1",
                    List.of());
              }
              return new DiagnosticModel.Decision(
                  "ask", "", "好的，已取消修改，改为只读分析。", 0, 10, 5, UUID.randomUUID().toString());
            });
    String task =
        service.create(
            1,
            host,
            "请修改 nginx",
            "",
            new TaskConfiguration.Options(null, null, null, null, null, "DEFAULT"));
    awaitStatus(task, "WAITING_APPROVAL");
    String approvalId = approval(task);

    service.decide(1, approvalId, false, "不用修改，改成只读分析", true);
    awaitWaiting(task);

    assertThat(rounds.get()).isEqualTo(2);
    assertThat(
            db.queryForObject(
                "SELECT status FROM tool_approval WHERE id=?", String.class, approvalId))
        .isEqualTo("REJECTED");
    var events = store.events(1, task, 0, 200);
    assertThat(events)
        .anySatisfy(
            event -> {
              assertThat(event.get("event_type")).isEqualTo("TOOL_RESULT");
              assertThat(event.get("payload_json").toString()).contains("REJECTED_BY_USER");
            })
        .anySatisfy(
            event -> {
              assertThat(event.get("event_type")).isEqualTo("USER_MESSAGE");
              assertThat(event.get("payload_json").toString()).contains("不用修改，改成只读分析");
            });
    AnthropicMessageValidator.validate(messages.reconstruct(task));
  }

  @Test
  void updatePolicyChangesTaskSnapshotMidConversation() {
    String task =
        service.create(
            1,
            host,
            "只保存问题",
            null,
            new TaskConfiguration.Options(null, null, null, null, null, "DEFAULT"));
    service.updatePolicy(1, task, "TRUSTED");
    String snapshotJson =
        db.queryForObject(
            "SELECT config_snapshot_json FROM agent_task WHERE id=?", String.class, task);
    assertThat(store.payload(snapshotJson).path("approvalPolicy").asText()).isEqualTo("TRUSTED");
  }

  @Test
  void approvalRaceDispatchesExactlyOnceAndEventsHaveNoGaps() throws Exception {
    String task = create(), approval = approval(task);
    verify(probes, never()).execute(anyLong(), anyLong(), anyString(), anyString());
    try (var pool = Executors.newFixedThreadPool(2)) {
      var results =
          pool.invokeAll(
              List.of(
                  () -> {
                    try {
                      service.decide(1, approval, true, "");
                      return true;
                    } catch (Exception e) {
                      return false;
                    }
                  },
                  () -> {
                    try {
                      service.decide(1, approval, true, "");
                      return true;
                    } catch (Exception e) {
                      return false;
                    }
                  }));
      int wins = 0;
      for (var result : results) if ((boolean) result.get()) wins++;
      assertThat(wins).isEqualTo(1);
    }
    for (int attempt = 0; attempt < 100; attempt++) {
      if ("WAITING_USER".equals(store.require(1, task).get("status"))) break;
      Thread.sleep(20);
    }
    verify(probes, times(1))
        .execute(anyLong(), anyLong(), eq("disk_usage"), eq("frozen-test-binding"));
    var events = store.events(1, task, 0, 200);
    for (int i = 0; i < events.size(); i++)
      assertThat(((Number) events.get(i).get("seq_no")).intValue()).isEqualTo(i + 1);
    assertThatThrownBy(() -> store.events(999, task, 0, 200))
        .isInstanceOf(com.opspilot.common.Api.Problem.class);
  }

  @Test
  void expiredRejectedAndCancelledApprovalsNeverExecute() {
    String expired = create();
    db.update(
        "UPDATE tool_approval SET expire_at=DATE_SUB(CURRENT_TIMESTAMP(6),INTERVAL 1 SECOND) WHERE task_id=?",
        expired);
    assertThatThrownBy(() -> service.decide(1, approval(expired), true, ""))
        .isInstanceOf(com.opspilot.common.Api.Problem.class);
    service.expire();
    assertThat(store.require(1, expired).get("status")).isEqualTo("WAITING_USER");
    String rejected = create();
    service.decide(1, approval(rejected), false, "declined");
    assertThat(store.require(1, rejected).get("status")).isEqualTo("WAITING_USER");
    String cancelled = create();
    service.cancel(1, cancelled);
    assertThatThrownBy(() -> service.decide(1, approval(cancelled), true, ""))
        .isInstanceOf(com.opspilot.common.Api.Problem.class);
    verify(probes, never()).execute(anyLong(), anyLong(), anyString(), anyString());
  }

  @Test
  void modelRequestsNextProbeAndNeedsFreshApproval() throws Exception {
    when(model.available()).thenReturn(true);
    when(model.next(anyMap()))
        .thenReturn(
            new DiagnosticModel.Decision(
                "probe", "memory", "需要继续检查内存", 0, 20, 10, UUID.randomUUID().toString()));
    String task = create();
    String pendingApprovalId =
        db.queryForObject(
            "SELECT id FROM tool_approval WHERE task_id=? AND status='PENDING_APPROVAL'",
            String.class,
            task);
    service.decide(1, pendingApprovalId, true, "");
    for (int attempt = 0; attempt < 100; attempt++) {
      if ("WAITING_APPROVAL".equals(store.require(1, task).get("status"))
          && ((Number) store.require(1, task).get("current_step")).intValue() == 2) break;
      Thread.sleep(20);
    }
    assertThat(store.require(1, task).get("status")).isEqualTo("WAITING_APPROVAL");
    assertThat(
            db.queryForObject(
                "SELECT COUNT(*) FROM tool_approval WHERE task_id=?", Integer.class, task))
        .isEqualTo(2);
    verify(probes, times(1)).execute(anyLong(), anyLong(), anyString(), anyString());
  }

  @Test
  void oneSuccessfulProbeCanFinishWithCitedEvidence() throws Exception {
    when(model.available()).thenReturn(true);
    when(model.next(anyMap()))
        .thenAnswer(
            invocation -> {
              Map<String, Object> task = invocation.getArgument(0);
              long evidence =
                  db.queryForObject(
                      "SELECT seq_no FROM agent_event WHERE task_id=? AND event_type='TOOL_RESULT' ORDER BY seq_no DESC LIMIT 1",
                      Long.class,
                      task.get("id"));
              return new DiagnosticModel.Decision(
                  "finish", "", "已依据采样结果完成诊断", evidence, 20, 10, UUID.randomUUID().toString());
            });
    String task = create();
    String pendingApprovalId =
        db.queryForObject(
            "SELECT id FROM tool_approval WHERE task_id=? AND status='PENDING_APPROVAL'",
            String.class,
            task);
    service.decide(1, pendingApprovalId, true, "");
    for (int attempt = 0; attempt < 100; attempt++) {
      if ("COMPLETED".equals(store.require(1, task).get("status"))) break;
      Thread.sleep(20);
    }
    assertThat(store.require(1, task).get("status")).isEqualTo("COMPLETED");
    verify(probes, times(1)).execute(anyLong(), anyLong(), anyString(), anyString());
  }

  @Test
  void modelCannotFinishWithoutEvidence() throws Exception {
    when(model.available()).thenReturn(true);
    when(model.next(anyMap()))
        .thenReturn(
            new DiagnosticModel.Decision(
                "finish", "", "没有证据的结束", 999999, 20, 10, UUID.randomUUID().toString()));
    String task = create();
    String pendingApprovalId =
        db.queryForObject(
            "SELECT id FROM tool_approval WHERE task_id=? AND status='PENDING_APPROVAL'",
            String.class,
            task);
    service.decide(1, pendingApprovalId, true, "");
    for (int attempt = 0; attempt < 100; attempt++) {
      if ("INSUFFICIENT_EVIDENCE".equals(store.require(1, task).get("status"))) break;
      Thread.sleep(20);
    }
    assertThat(store.require(1, task).get("status")).isEqualTo("INSUFFICIENT_EVIDENCE");
  }

  @Test
  void compressesOnlyCompletedToolGroupsAndRestoresFromCheckpoint() {
    String task = create();
    service.decide(1, approval(task), false, "declined");
    tx.executeWithoutResult(
        transaction -> {
          for (int i = 0; i < 12; i++) {
            String call = UUID.randomUUID().toString();
            store.event(task, "TOOL_CALL", call, Map.of("tool", "run_probe", "probeId", "memory"));
            store.event(
                task,
                "TOOL_RESULT",
                call,
                Map.of("status", "SUCCEEDED", "output", "x".repeat(9000) + i));
          }
        });
    String assembled = contexts.assemble(task, source -> "已确认事实与证据编号摘要");
    assertThat(assembled.length()).isLessThan(48000);
    assertThat(
            db.queryForObject(
                "SELECT COUNT(*) FROM agent_checkpoint WHERE task_id=?", Integer.class, task))
        .isEqualTo(1);
    assertThat(messages.reconstruct(task)).isNotEmpty();
    tx.executeWithoutResult(
        transaction ->
            store.event(
                task,
                "TOOL_CALL",
                UUID.randomUUID().toString(),
                Map.of("tool", "run_probe", "probeId", "load")));
    assertThatThrownBy(() -> messages.reconstruct(task)).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void changedIdentityAndRevocationNeverSendAndLeavePairedResults() throws Exception {
    String changed = create();
    assertThatThrownBy(() -> service.decide(999, approval(changed), true, ""))
        .isInstanceOf(com.opspilot.common.Api.Problem.class);
    when(probes.binding(1, host)).thenReturn("changed-host-identity");
    service.decide(1, approval(changed), true, "");
    for (int attempt = 0; attempt < 200; attempt++) {
      if ("WAITING_USER".equals(store.require(1, changed).get("status"))) break;
      Thread.sleep(10);
    }
    assertThat(store.require(1, changed).get("status")).isEqualTo("WAITING_USER");
    assertThat(messages.reconstruct(changed)).isNotEmpty();
    when(probes.binding(1, host)).thenReturn("frozen-test-binding");
    String revoked = create();
    when(probes.binding(1, host)).thenThrow(com.opspilot.common.Api.missing("Permission revoked"));
    service.decide(1, approval(revoked), true, "");
    for (int attempt = 0; attempt < 200; attempt++) {
      if ("WAITING_USER".equals(store.require(1, revoked).get("status"))) break;
      Thread.sleep(10);
    }
    assertThat(store.require(1, revoked).get("status")).isEqualTo("WAITING_USER");
    assertThat(messages.reconstruct(revoked)).isNotEmpty();
    verify(probes, never()).execute(anyLong(), anyLong(), anyString(), anyString());
  }

  @Test
  void tierFourRetainsOnlyCompleteRecentTurnsUnderSmallBudget() {
    String task = create();
    service.decide(1, approval(task), false, "declined");
    db.update(
        "UPDATE agent_task SET config_snapshot_json=JSON_SET(config_snapshot_json,'$.contextBudget',8000) WHERE id=?",
        task);
    tx.executeWithoutResult(
        transaction -> {
          for (int i = 0; i < 12; i++) {
            String call = UUID.randomUUID().toString();
            store.event(task, "TOOL_CALL", call, Map.of("tool", "run_probe", "probeId", "memory"));
            store.event(
                task,
                "TOOL_RESULT",
                call,
                Map.of("status", "SUCCEEDED", "output", "y".repeat(9000) + i));
          }
        });
    var summaries = new java.util.concurrent.atomic.AtomicInteger();
    String result =
        contexts.assemble(
            task,
            input -> summaries.getAndIncrement() == 0 ? "事实".repeat(5000) : "任务目标与证据编号、已确认事实和待验证项");
    assertThat(summaries.get()).isEqualTo(2);
    assertThat(
            db.queryForObject(
                "SELECT compression_tier FROM agent_checkpoint WHERE task_id=? ORDER BY id DESC LIMIT 1",
                String.class,
                task))
        .isEqualTo("TIER_4");
    assertThat(new TokenEstimator().estimate(result)).isLessThan(6000);
    assertThat(messages.reconstruct(task)).isNotEmpty();
  }

  @Test
  void threeCallsFromOneTurnRequireThreeApprovalsAndReconstructAsOneAssistant() throws Exception {
    when(model.available()).thenReturn(true);
    String responseId = UUID.randomUUID().toString();
    var second =
        new DiagnosticModel.Decision(
            "probe",
            "load",
            "",
            0,
            100,
            20,
            responseId,
            "{\"probeId\":\"load\"}",
            "toolu_second",
            List.of());
    var third =
        new DiagnosticModel.Decision(
            "probe",
            "processes",
            "",
            0,
            100,
            20,
            responseId,
            "{\"probeId\":\"processes\"}",
            "toolu_third",
            List.of());
    var first =
        new DiagnosticModel.Decision(
            "probe",
            "memory",
            "并行提议三个独立探针",
            0,
            100,
            20,
            responseId,
            "{\"probeId\":\"memory\"}",
            "toolu_first",
            List.of(second, third));
    var rounds = new java.util.concurrent.atomic.AtomicInteger();
    when(model.next(anyMap()))
        .thenAnswer(
            invocation -> {
              if (rounds.getAndIncrement() == 0) return first;
              Map<String, Object> task = invocation.getArgument(0);
              long seq =
                  db.queryForObject(
                      "SELECT MAX(seq_no) FROM agent_event WHERE task_id=? AND event_type='TOOL_RESULT'",
                      Long.class,
                      task.get("id"));
              return new DiagnosticModel.Decision(
                  "finish", "", "依据三条证据完成", seq, 100, 20, UUID.randomUUID().toString());
            });
    String task = create();
    String previous = approval(task);
    service.decide(1, previous, true, "");
    for (int index = 0; index < 3; index++) {
      String pending = null;
      for (int attempt = 0; attempt < 200; attempt++) {
        var rows =
            db.queryForList(
                "SELECT id FROM tool_approval WHERE task_id=? AND status='PENDING_APPROVAL'",
                String.class,
                task);
        if (!rows.isEmpty() && !rows.getFirst().equals(previous)) {
          pending = rows.getFirst();
          break;
        }
        Thread.sleep(10);
      }
      assertThat(pending).isNotNull();
      verify(probes, times(index + 1)).execute(anyLong(), anyLong(), anyString(), anyString());
      service.decide(1, pending, true, "");
      previous = pending;
    }
    for (int attempt = 0; attempt < 200; attempt++) {
      if ("COMPLETED".equals(store.require(1, task).get("status"))) break;
      Thread.sleep(10);
    }
    assertThat(store.require(1, task).get("status")).isEqualTo("COMPLETED");
    assertThat(
            messages.reconstruct(task).stream()
                .filter(
                    message ->
                        message
                                instanceof
                                org.springframework.ai.chat.messages.AssistantMessage assistant
                            && assistant.getToolCalls().size() == 3)
                .count())
        .isEqualTo(1);
    verify(probes, times(4)).execute(anyLong(), anyLong(), anyString(), anyString());
  }

  @Test
  void compressedNativeRequestKeepsValidPairsAndBillsSummariesSeparately() throws Exception {
    String task = create();
    service.decide(1, approval(task), false, "declined");
    db.update(
        "UPDATE agent_task SET config_snapshot_json=JSON_SET(config_snapshot_json,'$.contextBudget',8000) WHERE id=?",
        task);
    tx.executeWithoutResult(
        transaction -> {
          for (int i = 0; i < 12; i++) {
            String call = UUID.randomUUID().toString();
            store.event(task, "TOOL_CALL", call, Map.of("tool", "run_probe", "probeId", "memory"));
            store.event(
                task,
                "TOOL_RESULT",
                call,
                Map.of(
                    "status",
                    "SUCCEEDED",
                    "output",
                    "z".repeat(9000) + i,
                    "sampledAt",
                    Instant.now().toString()));
          }
        });
    long evidence =
        db.queryForObject(
            "SELECT MAX(seq_no) FROM agent_event WHERE task_id=? AND event_type='TOOL_RESULT'",
            Long.class,
            task);
    var server =
        com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    var summaries = new java.util.concurrent.atomic.AtomicInteger();
    server.createContext(
        "/v1/messages",
        exchange -> {
          var request = store.json.readTree(exchange.getRequestBody());
          boolean summary = !request.has("tools");
          if (summary) summaries.incrementAndGet();
          var block =
              summary
                  ? Map.of("type", "text", "text", "任务目标、事实与证据编号摘要")
                  : Map.of(
                      "type",
                      "tool_use",
                      "id",
                      "toolu_compressed_finish",
                      "name",
                      "finish_task",
                      "input",
                      Map.of("text", "已根据保留证据完成诊断", "evidenceSeq", evidence));
          byte[] body =
              store
                  .encode(
                      Map.of(
                          "id",
                          "msg_fixture",
                          "type",
                          "message",
                          "role",
                          "assistant",
                          "model",
                          "claude-sonnet-4-5",
                          "content",
                          List.of(block),
                          "stop_reason",
                          summary ? "end_turn" : "tool_use",
                          "usage",
                          Map.of("input_tokens", 100, "output_tokens", 20)))
                  .getBytes(java.nio.charset.StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();
    try {
      var actual =
          new DiagnosticModel(
              store,
              contexts,
              messages,
              "fixture-only",
              "claude-sonnet-4-5",
              "http://127.0.0.1:" + server.getAddress().getPort());
      var decision = actual.next(store.require(1, task));
      assertThat(decision.action()).isEqualTo("finish");
      assertThat(decision.evidenceSeq()).isEqualTo(evidence);
      assertThat(summaries.get()).isEqualTo(2);
      assertThat(
              db.queryForObject(
                  "SELECT COUNT(*) FROM llm_token_usage WHERE task_id=? AND call_purpose='CONTEXT_SUMMARY'",
                  Integer.class,
                  task))
          .isEqualTo(2);
      assertThat(
              db.queryForObject(
                  "SELECT COUNT(*) FROM llm_token_usage WHERE task_id=? AND call_purpose='AGENT_STEP'",
                  Integer.class,
                  task))
          .isEqualTo(1);
      AnthropicMessageValidator.validate(messages.reconstruct(task));
    } finally {
      server.stop(0);
    }
  }

  @Test
  void recoveryPreservesUnknownResultsWithoutResending() {
    String task = create();
    String approval = approval(task);
    String call =
        db.queryForObject(
            "SELECT tool_call_id FROM tool_approval WHERE id=?", String.class, approval);
    db.update("UPDATE tool_approval SET status='APPROVED' WHERE id=?", approval);
    db.update(
        "INSERT INTO tool_execution(tool_call_id,task_id,approval_id,status) VALUES(?,?,?,'DISPATCHING')",
        call,
        task,
        approval);
    db.update("UPDATE agent_task SET status='RUNNING' WHERE id=?", task);
    service.recover();
    assertThat(store.require(1, task).get("status")).isEqualTo("NEEDS_RECONCILIATION");
    assertThat(
            db.queryForObject(
                "SELECT status FROM tool_execution WHERE tool_call_id=?", String.class, call))
        .isEqualTo("UNKNOWN");
    verify(probes, never()).execute(anyLong(), anyLong(), anyString(), anyString());
  }
}
