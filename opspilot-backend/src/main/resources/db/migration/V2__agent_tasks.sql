CREATE TABLE agent_task (
 id CHAR(36) PRIMARY KEY, user_id BIGINT NOT NULL, host_id BIGINT NOT NULL,
 title VARCHAR(100) NOT NULL, user_goal LONGTEXT NOT NULL,
 status VARCHAR(32) NOT NULL, current_step INT NOT NULL DEFAULT 0,
 max_steps INT NOT NULL DEFAULT 25, last_seq_no BIGINT NOT NULL DEFAULT 0,
 config_snapshot_json LONGTEXT NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
 INDEX idx_owner (user_id,created_at), FOREIGN KEY(host_id) REFERENCES ssh_host(id)
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE agent_event (
 id BIGINT AUTO_INCREMENT PRIMARY KEY, task_id CHAR(36) NOT NULL, seq_no BIGINT NOT NULL,
 event_type VARCHAR(32) NOT NULL, tool_call_id CHAR(36), payload_json LONGTEXT NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE KEY uk_task_seq(task_id,seq_no), FOREIGN KEY(task_id) REFERENCES agent_task(id)
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE tool_approval (
 id CHAR(36) PRIMARY KEY, task_id CHAR(36) NOT NULL, tool_call_id CHAR(36) NOT NULL UNIQUE,
 probe_id VARCHAR(32) NOT NULL, binding_json LONGTEXT NOT NULL, status VARCHAR(32) NOT NULL,
 reviewer_comment VARCHAR(1000), expire_at TIMESTAMP(6) NOT NULL,
 FOREIGN KEY(task_id) REFERENCES agent_task(id)
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE tool_execution (
 tool_call_id CHAR(36) PRIMARY KEY, task_id CHAR(36) NOT NULL, approval_id CHAR(36) NOT NULL UNIQUE,
 status VARCHAR(32) NOT NULL, result_json LONGTEXT,
 FOREIGN KEY(task_id) REFERENCES agent_task(id)
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE llm_token_usage (
 llm_call_id CHAR(36) PRIMARY KEY, task_id CHAR(36) NOT NULL, input_tokens BIGINT NOT NULL,
 output_tokens BIGINT NOT NULL, cache_creation_tokens BIGINT NOT NULL, cache_read_tokens BIGINT NOT NULL,
 call_purpose VARCHAR(32) NOT NULL, model_name VARCHAR(100) NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 FOREIGN KEY(task_id) REFERENCES agent_task(id)
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
