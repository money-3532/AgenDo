ALTER TABLE user_account
    ADD COLUMN email VARCHAR(254) COLLATE utf8mb4_0900_bin NULL UNIQUE,
    ADD COLUMN phone VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NULL UNIQUE,
    ADD COLUMN credential_version BIGINT NOT NULL DEFAULT 0;

CREATE TABLE account_verification_limit (
    limit_key BINARY(32) PRIMARY KEY,
    window_started_at DATETIME(3) NOT NULL,
    request_count INT NOT NULL,
    last_requested_at DATETIME(3) NULL,
    KEY account_verification_limit_expiry (window_started_at)
) ENGINE=InnoDB;

CREATE TABLE account_verification (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    purpose ENUM('REGISTER', 'RESET', 'BIND') NOT NULL,
    contact_key BINARY(32) NOT NULL,
    code_digest BINARY(32) NOT NULL,
    account_id BIGINT UNSIGNED NULL,
    credential_version BIGINT NULL,
    expires_at DATETIME(3) NOT NULL,
    failed_attempts TINYINT NOT NULL DEFAULT 0,
    spent BOOLEAN NOT NULL DEFAULT FALSE,
    KEY account_verification_contact (contact_key, purpose, spent),
    KEY account_verification_expiry (expires_at)
) ENGINE=InnoDB;
