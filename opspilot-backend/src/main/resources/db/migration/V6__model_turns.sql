ALTER TABLE agent_task ADD model_claimed BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE agent_event ADD llm_call_id CHAR(36) NULL, ADD step_no INT NULL;
ALTER TABLE tool_approval MODIFY tool_call_id VARCHAR(128) NOT NULL;
ALTER TABLE agent_event MODIFY tool_call_id VARCHAR(128) NULL;
ALTER TABLE tool_execution MODIFY tool_call_id VARCHAR(128) NOT NULL;
CREATE TABLE agent_tool_call (
 task_id CHAR(36) NOT NULL, tool_call_id VARCHAR(128) NOT NULL, llm_call_id CHAR(36) NOT NULL,
 position_no INT NOT NULL, tool_name VARCHAR(64) NOT NULL, args_json LONGTEXT NOT NULL,
 status VARCHAR(24) NOT NULL,
 PRIMARY KEY(task_id,tool_call_id), UNIQUE KEY uk_turn_position(llm_call_id,position_no),
 FOREIGN KEY(task_id) REFERENCES agent_task(id)
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
