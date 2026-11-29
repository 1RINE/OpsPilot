CREATE TABLE agent_context_pruning (
 task_id CHAR(36) NOT NULL, first_seq BIGINT NOT NULL, last_seq BIGINT NOT NULL,
 reason VARCHAR(40) NOT NULL, PRIMARY KEY(task_id,first_seq),
 FOREIGN KEY(task_id) REFERENCES agent_task(id)
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
ALTER TABLE llm_token_usage ADD estimated_input_tokens BIGINT NULL;
