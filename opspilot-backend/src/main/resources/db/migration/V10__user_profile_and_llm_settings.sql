ALTER TABLE sys_user
    ADD display_name VARCHAR(64) NULL,
    ADD avatar_data MEDIUMTEXT NULL;

CREATE TABLE user_llm_settings (
    user_id BIGINT PRIMARY KEY,
    api_base_url VARCHAR(512) NULL,
    encrypted_api_key LONGTEXT NULL,
    api_key_iv VARCHAR(16) NULL,
    api_key_hint VARCHAR(32) NULL,
    model_name VARCHAR(120) NULL,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    FOREIGN KEY (user_id) REFERENCES sys_user (id)
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
