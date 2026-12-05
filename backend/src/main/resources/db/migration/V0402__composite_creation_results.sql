CREATE TABLE composite_creation_result (
    user_id BIGINT UNSIGNED NOT NULL,
    operation_kind VARCHAR(16) NOT NULL,
    request_id CHAR(36) NOT NULL,
    fingerprint BINARY(32) NOT NULL,
    response JSON NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    PRIMARY KEY (user_id, operation_kind, request_id)
) ENGINE=InnoDB;
