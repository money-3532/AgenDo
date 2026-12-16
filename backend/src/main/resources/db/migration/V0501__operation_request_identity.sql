ALTER TABLE operation
    ADD COLUMN request_key BINARY(16) NULL,
    ADD UNIQUE KEY operation_request_key (user_id, request_key);

ALTER TABLE operation_plan
    ADD COLUMN confirmed_revision BIGINT UNSIGNED NULL;
