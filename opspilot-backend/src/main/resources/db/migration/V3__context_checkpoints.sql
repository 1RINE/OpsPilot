CREATE TABLE agent_checkpoint (
 id BIGINT AUTO_INCREMENT PRIMARY KEY, task_id CHAR(36) NOT NULL,
 checkpoint_seq_no BIGINT NOT NULL, compression_tier VARCHAR(16) NOT NULL,
 summary_markdown LONGTEXT NOT NULL, estimated_tokens INT NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 INDEX idx_checkpoint(task_id,checkpoint_seq_no), FOREIGN KEY(task_id) REFERENCES agent_task(id)
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
