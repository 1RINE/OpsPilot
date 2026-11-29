CREATE TABLE sys_user (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    username VARCHAR(64) NOT NULL UNIQUE,
    password_hash VARCHAR(100) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6)
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE ssh_host (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    name VARCHAR(100) NOT NULL,
    hostname VARCHAR(253) NOT NULL,
    verified_host_key VARCHAR(64) NOT NULL,
    port INT NOT NULL,
    username VARCHAR(100) NOT NULL,
    auth_type VARCHAR(16) NOT NULL,
    encrypted_secret LONGTEXT NOT NULL,
    secret_iv VARCHAR(16) NOT NULL,
    encrypted_passphrase LONGTEXT,
    passphrase_iv VARCHAR(16),
    os_info_json LONGTEXT,
    last_seen_at TIMESTAMP(6),
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    FOREIGN KEY (user_id) REFERENCES sys_user (id)
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE ssh_session (
    id CHAR(36) PRIMARY KEY,
    user_id BIGINT NOT NULL,
    host_id BIGINT NOT NULL,
    title VARCHAR(100) NOT NULL,
    status VARCHAR(16) NOT NULL,
    cols INT NOT NULL,
    pty_rows INT NOT NULL,
    last_active_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    closed_at TIMESTAMP(6),
    INDEX idx_session_owner (user_id, status, created_at),
    FOREIGN KEY (user_id) REFERENCES sys_user (id),
    FOREIGN KEY (host_id) REFERENCES ssh_host (id) ON DELETE CASCADE
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
