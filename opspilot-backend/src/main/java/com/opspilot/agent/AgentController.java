package com.opspilot.agent;

import com.opspilot.auth.AuthController;
import com.opspilot.auth.LlmSettingsService;
import com.opspilot.common.Api;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class AgentController {
  private final AgentService service;
  private final AgentStore store;
  private final TaskConfiguration configuration;
  private final LlmSettingsService llmSettings;

  public AgentController(
      AgentService service,
      AgentStore store,
      TaskConfiguration configuration,
      LlmSettingsService llmSettings) {
    this.service = service;
    this.store = store;
    this.configuration = configuration;
    this.llmSettings = llmSettings;
  }

  record Start(
      @Min(1) long hostId,
      @NotBlank @Size(max = 4000) String goal,
      @Size(max = 64) String probeId,
      @Valid TaskConfiguration.Options options) {}

  record Decision(@Size(max = 1000) String reason, Boolean continueAfterReject) {}

  record PolicyUpdate(@NotBlank String approvalPolicy) {}

  record Message(@NotBlank @Size(max = 4000) String text) {}

  @GetMapping("/task-options")
  Object options(@AuthenticationPrincipal Jwt jwt) {
    long owner = AuthController.owner(jwt);
    var result =
        new java.util.LinkedHashMap<String, Object>(
            configuration.capabilities(llmSettings.customModel(owner)));
    result.put("modelAvailable", service.modelAvailable(owner));
    return new Api.Response<>(result);
  }

  @GetMapping("/usage")
  Object usage(@AuthenticationPrincipal Jwt jwt) {
    return new Api.Response<>(
        store.db.queryForList(
            """
            SELECT u.task_id,u.model_name,u.call_purpose,COUNT(*) AS calls,
            SUM(u.input_tokens) AS input_tokens,
            SUM(u.input_tokens IS NULL OR u.output_tokens IS NULL) AS unknown_calls,SUM(u.output_tokens) AS output_tokens,
            SUM(u.cache_creation_tokens) AS cache_creation_tokens,SUM(u.cache_read_tokens) AS cache_read_tokens
            FROM llm_token_usage u JOIN agent_task t ON t.id=u.task_id WHERE t.user_id=?
            GROUP BY u.task_id,u.model_name,u.call_purpose
            """,
            AuthController.owner(jwt)));
  }

  @GetMapping("/approvals")
  Object pending(@AuthenticationPrincipal Jwt jwt) {
    return new Api.Response<>(
        store.db.queryForList(
            """
        SELECT a.id,a.task_id,a.probe_id,a.status,a.expire_at,a.args_json
        FROM tool_approval a JOIN agent_task t ON t.id=a.task_id
        WHERE t.user_id=? AND a.status='PENDING_APPROVAL' AND a.expire_at>CURRENT_TIMESTAMP(6)
        ORDER BY a.expire_at
        """,
            AuthController.owner(jwt)));
  }

  @GetMapping("/tasks")
  Object list(@AuthenticationPrincipal Jwt jwt) {
    return new Api.Response<>(
        store.db.queryForList(
            "SELECT * FROM agent_task WHERE user_id=? ORDER BY created_at DESC LIMIT 100",
            AuthController.owner(jwt)));
  }

  @PostMapping("/tasks")
  Object create(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Start input) {
    return new Api.Response<>(
        Map.of(
            "id",
            service.create(
                AuthController.owner(jwt),
                input.hostId(),
                input.goal(),
                input.probeId(),
                input.options())));
  }

  @GetMapping("/tasks/{id}")
  Object detail(@AuthenticationPrincipal Jwt jwt, @PathVariable String id) {
    long owner = AuthController.owner(jwt);
    var task = store.require(owner, id);
    var approvals =
        store.db.queryForList(
            """
                SELECT a.id,a.probe_id,a.status,a.expire_at,a.args_json,h.name AS host_name,
                COALESCE(a.target_hostname,h.hostname) AS hostname,a.target_port,a.execution_username,
                a.host_fingerprint,a.tool_version,a.matched_rules_json,a.risk_level AS risk
                FROM tool_approval a JOIN agent_task t ON t.id=a.task_id JOIN ssh_host h ON h.id=t.host_id
                WHERE a.task_id=?
                """,
            id);
    approvals.forEach(
        approval ->
            approval.put(
                "command",
                com.opspilot.host.ProbeExecutor.COMMANDS.getOrDefault(
                    approval.get("probe_id").toString(), "")));
    return new Api.Response<>(Map.of("task", task, "approvals", approvals));
  }

  @GetMapping("/tasks/{id}/events")
  Object events(
      @AuthenticationPrincipal Jwt jwt,
      @PathVariable String id,
      @RequestParam(defaultValue = "0") long afterSeq,
      @RequestParam(defaultValue = "200") int limit) {
    return new Api.Response<>(store.events(AuthController.owner(jwt), id, afterSeq, limit));
  }

  @PostMapping("/tasks/{id}/cancel")
  Object cancel(@AuthenticationPrincipal Jwt jwt, @PathVariable String id) {
    service.cancel(AuthController.owner(jwt), id);
    return new Api.Response<>(true);
  }

  @PostMapping("/tasks/{id}/reconcile")
  Object reconcile(
      @AuthenticationPrincipal Jwt jwt,
      @PathVariable String id,
      @Valid @RequestBody Decision input) {
    service.reconcile(AuthController.owner(jwt), id, input.reason());
    return new Api.Response<>(true);
  }

  @PostMapping("/tasks/{id}/messages")
  Object message(
      @AuthenticationPrincipal Jwt jwt,
      @PathVariable String id,
      @Valid @RequestBody Message input) {
    service.message(AuthController.owner(jwt), id, input.text());
    return new Api.Response<>(true);
  }

  @PostMapping("/tasks/{id}/resume")
  Object resume(@AuthenticationPrincipal Jwt jwt, @PathVariable String id) {
    service.resume(AuthController.owner(jwt), id);
    return new Api.Response<>(true);
  }

  @PutMapping("/tasks/{id}/policy")
  Object updatePolicy(
      @AuthenticationPrincipal Jwt jwt,
      @PathVariable String id,
      @Valid @RequestBody PolicyUpdate input) {
    service.updatePolicy(AuthController.owner(jwt), id, input.approvalPolicy());
    return new Api.Response<>(true);
  }

  @PostMapping("/approvals/{id}/{decision}")
  Object decide(
      @AuthenticationPrincipal Jwt jwt,
      @PathVariable String id,
      @PathVariable String decision,
      @Valid @RequestBody Decision input) {
    if (!decision.equals("approve") && !decision.equals("reject")) throw Api.badInput("审批决议无效");
    service.decide(
        AuthController.owner(jwt),
        id,
        decision.equals("approve"),
        input.reason() == null ? "" : input.reason(),
        Boolean.TRUE.equals(input.continueAfterReject()));
    return new Api.Response<>(true);
  }
}
