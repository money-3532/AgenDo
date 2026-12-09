ALTER TABLE asset_stage
    ADD COLUMN session_id BINARY(16) NULL,
    ADD COLUMN original_filename VARCHAR(255) NULL,
    ADD COLUMN mime_type VARCHAR(127) NULL,
    ADD COLUMN file_size BIGINT UNSIGNED NULL,
    ADD INDEX stage_session (session_id, status, expires_at);

CREATE TABLE asset_save_result (
    user_id BIGINT UNSIGNED NOT NULL,
    request_key BINARY(16) NOT NULL,
    fingerprint BINARY(32) NOT NULL,
    asset_id BIGINT UNSIGNED NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    PRIMARY KEY (user_id, request_key)
) ENGINE=InnoDB;
