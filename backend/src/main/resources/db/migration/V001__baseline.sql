-- Agendo initial schema for MySQL 8.4.

CREATE TABLE user_account (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    login_name VARCHAR(80) NOT NULL UNIQUE,
    password_hash VARCHAR(255) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at DATETIME(3) NOT NULL
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

CREATE TABLE user_session (
    id BINARY(16) PRIMARY KEY,
    user_id BIGINT UNSIGNED NOT NULL,
    token_hash BINARY(32) NOT NULL UNIQUE,
    expires_at DATETIME(3) NOT NULL,
    revoked_at DATETIME(3) NULL,
    KEY session_user (user_id, revoked_at),
    FOREIGN KEY (user_id) REFERENCES user_account (id)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

CREATE TABLE todo (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT UNSIGNED NOT NULL,
    title VARCHAR(200) NOT NULL,
    description TEXT NULL,
    status VARCHAR(12) NOT NULL DEFAULT 'OPEN',
    priority VARCHAR(12) NOT NULL DEFAULT 'NORMAL',
    deadline_kind VARCHAR(8) NULL,
    deadline_date DATE NULL,
    deadline_time TIME(0) NULL,
    deadline_cycle BIGINT UNSIGNED NOT NULL DEFAULT 0,
    reminder_control VARCHAR(8) NOT NULL DEFAULT 'ENABLED',
    resume_at DATETIME(3) NULL,
    deleted_at DATETIME(3) NULL,
    revision BIGINT UNSIGNED NOT NULL DEFAULT 1,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    KEY todo_list (user_id, deleted_at, deadline_date, deadline_time, id),
    CHECK (status IN ('OPEN', 'COMPLETED', 'CANCELED')),
    CHECK (priority IN ('NORMAL', 'URGENT', 'IMPORTANT', 'DEFERABLE')),
    CHECK (
        (deadline_kind IS NULL AND deadline_date IS NULL AND deadline_time IS NULL)
        OR (deadline_kind IS NOT NULL AND deadline_kind = 'DATE' AND deadline_date IS NOT NULL AND deadline_time IS NULL)
        OR (deadline_kind IS NOT NULL AND deadline_kind = 'DATETIME' AND deadline_date IS NOT NULL AND deadline_time IS NOT NULL
            AND deadline_time >= '00:00:00' AND deadline_time < '24:00:00')
    ),
    CHECK ((reminder_control = 'PAUSED' AND resume_at IS NOT NULL)
        OR (reminder_control IN ('ENABLED', 'CLOSED') AND resume_at IS NULL))
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

CREATE TABLE calendar_event (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT UNSIGNED NOT NULL,
    series_id BIGINT UNSIGNED NULL,
    is_anchor BOOLEAN NOT NULL DEFAULT FALSE,
    anchor_key BIGINT UNSIGNED GENERATED ALWAYS AS (IF(is_anchor, series_id, NULL)) STORED,
    segment_state VARCHAR(12) NOT NULL DEFAULT 'ACTIVE',
    start_no BIGINT UNSIGNED NULL,
    end_no_exclusive BIGINT UNSIGNED NULL,
    title VARCHAR(200) NULL,
    description TEXT NULL,
    location VARCHAR(255) NULL,
    first_local_date DATE NULL,
    all_day BOOLEAN NULL,
    start_local_time TIME(0) NULL,
    end_local_time TIME(0) NULL,
    recurrence VARCHAR(8) NULL,
    weekday_mask TINYINT UNSIGNED NULL,
    month_day TINYINT UNSIGNED NULL,
    reminder JSON NULL,
    deletion_ranges JSON NULL,
    deleted_at DATETIME(3) NULL,
    revision BIGINT UNSIGNED NOT NULL DEFAULT 1,
    created_at DATETIME(3) NOT NULL,
    UNIQUE KEY calendar_one_anchor (anchor_key),
    KEY calendar_user_date (user_id, deleted_at, first_local_date, id),
    KEY calendar_series (user_id, series_id, segment_state, start_no),
    CHECK (segment_state IN ('ACTIVE', 'SUPERSEDED', 'PURGED')),
    CHECK ((series_id IS NULL AND NOT is_anchor AND start_no IS NULL
            AND end_no_exclusive IS NULL AND recurrence IS NULL)
        OR (series_id IS NOT NULL AND start_no IS NOT NULL AND start_no >= 1
            AND (end_no_exclusive IS NULL OR end_no_exclusive > start_no)
            AND (segment_state = 'PURGED' OR (recurrence IS NOT NULL AND recurrence IN ('DAILY', 'WEEKLY', 'MONTHLY'))))),
    CHECK (segment_state <> 'PURGED' OR
        (is_anchor AND title IS NULL AND description IS NULL AND location IS NULL AND reminder IS NULL AND deletion_ranges IS NULL)),
    CHECK (segment_state = 'PURGED' OR (title IS NOT NULL AND first_local_date IS NOT NULL
        AND all_day IS NOT NULL AND ((all_day AND start_local_time IS NULL AND end_local_time IS NULL)
            OR (NOT all_day AND start_local_time IS NOT NULL AND end_local_time IS NOT NULL
                AND start_local_time >= '00:00:00' AND end_local_time < '24:00:00'
                AND end_local_time >= start_local_time)))),
    CHECK (recurrence IS NULL OR
        (recurrence = 'DAILY' AND weekday_mask IS NULL AND month_day IS NULL) OR
        (recurrence = 'WEEKLY' AND weekday_mask IS NOT NULL AND weekday_mask BETWEEN 1 AND 127 AND month_day IS NULL) OR
        (recurrence = 'MONTHLY' AND weekday_mask IS NULL AND month_day IS NOT NULL AND month_day BETWEEN 1 AND 31))
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

CREATE TABLE calendar_occurrence_override (
    series_id BIGINT UNSIGNED NOT NULL,
    occurrence_no BIGINT UNSIGNED NOT NULL,
    event_id BIGINT UNSIGNED NOT NULL,
    original_start_at DATETIME(3) NOT NULL,
    effective_start_at DATETIME(3) NOT NULL,
    fields JSON NULL,
    historical_snapshot JSON NULL,
    skip_mode VARCHAR(12) NOT NULL DEFAULT 'VISIBLE',
    PRIMARY KEY (series_id, occurrence_no),
    KEY calendar_moved (series_id, effective_start_at, occurrence_no),
    KEY calendar_override_segment (event_id),
    FOREIGN KEY (event_id) REFERENCES calendar_event (id),
    CHECK (occurrence_no >= 1),
    CHECK (skip_mode IN ('VISIBLE', 'RECYCLED', 'PURGED'))
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

CREATE TABLE note (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT UNSIGNED NOT NULL,
    title VARCHAR(200) NOT NULL,
    content JSON NULL,
    content_text TEXT NULL,
    attachment_ids JSON NOT NULL,
    deleted_at DATETIME(3) NULL,
    revision BIGINT UNSIGNED NOT NULL DEFAULT 1,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    KEY note_user_date (user_id, deleted_at, updated_at, id),
    CHECK (JSON_TYPE(attachment_ids) = 'ARRAY')
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

CREATE TABLE asset (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT UNSIGNED NOT NULL,
    object_key VARBINARY(255) NOT NULL UNIQUE,
    original_filename VARCHAR(255) NOT NULL,
    name VARCHAR(255) NOT NULL,
    purpose VARCHAR(500) NULL,
    keywords JSON NOT NULL,
    is_library_member BOOLEAN NOT NULL DEFAULT FALSE,
    mime_type VARCHAR(127) NOT NULL,
    file_size BIGINT UNSIGNED NOT NULL,
    status VARCHAR(16) NOT NULL,
    uploaded_at DATETIME(3) NOT NULL,
    deleted_at DATETIME(3) NULL,
    revision BIGINT UNSIGNED NOT NULL DEFAULT 1,
    KEY asset_library (user_id, status, is_library_member, uploaded_at, id),
    KEY asset_cleanup (status, deleted_at, id),
    CHECK (status IN ('ACTIVE', 'IN_RECYCLE_BIN', 'DELETING')),
    CHECK ((status = 'ACTIVE' AND deleted_at IS NULL) OR (status <> 'ACTIVE' AND deleted_at IS NOT NULL)),
    CHECK (JSON_TYPE(keywords) = 'ARRAY')
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

CREATE TABLE asset_stage (
    id BINARY(16) PRIMARY KEY,
    user_id BIGINT UNSIGNED NOT NULL,
    interaction_id BINARY(16) NULL,
    object_key VARBINARY(255) NOT NULL UNIQUE,
    status VARCHAR(12) NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    KEY stage_cleanup (status, expires_at),
    CHECK (status IN ('UPLOADING', 'READY', 'CLEANING'))
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

CREATE TABLE relation (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT UNSIGNED NOT NULL,
    left_kind VARCHAR(8) NOT NULL,
    left_id BIGINT UNSIGNED NOT NULL,
    right_kind VARCHAR(8) NOT NULL,
    right_id BIGINT UNSIGNED NOT NULL,
    created_at DATETIME(3) NOT NULL,
    UNIQUE KEY relation_active_unique (user_id, left_kind, left_id, right_kind, right_id),
    KEY relation_target (user_id, right_kind, right_id),
    CHECK ((left_kind = 'TODO' AND right_kind IN ('CALENDAR', 'NOTE', 'ASSET')) OR
        (left_kind = 'CALENDAR' AND right_kind IN ('NOTE', 'ASSET')))
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

CREATE TABLE relation_missing (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT UNSIGNED NOT NULL,
    object_kind VARCHAR(8) NOT NULL,
    object_id BIGINT UNSIGNED NOT NULL,
    former_target_kind VARCHAR(8) NOT NULL,
    removed_at DATETIME(3) NOT NULL,
    KEY relation_missing_owner (user_id, object_kind, object_id)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

CREATE TABLE operation (
    id BINARY(16) PRIMARY KEY,
    user_id BIGINT UNSIGNED NOT NULL,
    session_id BINARY(16) NOT NULL,
    current_version INT UNSIGNED NOT NULL,
    revision BIGINT UNSIGNED NOT NULL DEFAULT 1,
    generation BIGINT UNSIGNED NOT NULL DEFAULT 0,
    phase VARCHAR(16) NOT NULL,
    stop_reason VARCHAR(24) NULL,
    shortcut_closed_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL,
    KEY operation_session (user_id, session_id, phase)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

CREATE TABLE operation_plan (
    operation_id BINARY(16) NOT NULL,
    version INT UNSIGNED NOT NULL,
    fingerprint BINARY(32) NOT NULL,
    snapshot JSON NOT NULL,
    confirmed_at DATETIME(3) NULL,
    PRIMARY KEY (operation_id, version),
    FOREIGN KEY (operation_id) REFERENCES operation (id),
    CHECK (version >= 1)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

CREATE TABLE operation_step (
    operation_id BINARY(16) NOT NULL,
    plan_version INT UNSIGNED NOT NULL,
    step_no INT UNSIGNED NOT NULL,
    state VARCHAR(16) NOT NULL,
    reason_code VARCHAR(32) NULL,
    execution_id BIGINT UNSIGNED NULL,
    PRIMARY KEY (operation_id, plan_version, step_no),
    FOREIGN KEY (operation_id, plan_version) REFERENCES operation_plan (operation_id, version),
    CHECK (step_no >= 1)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

CREATE TABLE execution_receipt (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT UNSIGNED NOT NULL,
    operation_id BINARY(16) NOT NULL,
    plan_version INT UNSIGNED NOT NULL,
    step_no INT UNSIGNED NOT NULL,
    direction VARCHAR(8) NOT NULL,
    confirmation_batch INT UNSIGNED NOT NULL DEFAULT 0,
    reverse_instruction BINARY(32) NULL,
    reverse_committed_key BINARY(32) GENERATED ALWAYS AS (IF(committed_at IS NULL, NULL, reverse_instruction)) STORED,
    allowed_generation BIGINT UNSIGNED NULL,
    parameter_fingerprint BINARY(32) NOT NULL,
    committed_at DATETIME(3) NULL,
    result_data JSON NULL,
    change_seq BIGINT UNSIGNED NULL,
    UNIQUE KEY receipt_identity (user_id, operation_id, plan_version, step_no, direction, confirmation_batch),
    UNIQUE KEY reverse_success_once (user_id, operation_id, reverse_committed_key),
    UNIQUE KEY receipt_change_order (user_id, change_seq),
    KEY receipt_operation (user_id, operation_id, direction, change_seq),
    CHECK ((direction = 'FORWARD' AND confirmation_batch = 0 AND reverse_instruction IS NULL)
        OR (direction = 'REVERSE' AND confirmation_batch > 0 AND reverse_instruction IS NOT NULL)),
    CHECK ((committed_at IS NULL AND result_data IS NULL AND change_seq IS NULL)
        OR (committed_at IS NOT NULL AND result_data IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

CREATE TABLE reminder_schedule (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT UNSIGNED NOT NULL,
    schedule_key VARBINARY(128) NOT NULL,
    source_kind VARCHAR(8) NOT NULL,
    source_id BIGINT UNSIGNED NOT NULL,
    occurrence_no BIGINT UNSIGNED NULL,
    cycle_no BIGINT UNSIGNED NULL,
    reminder_kind VARCHAR(16) NOT NULL,
    trigger_at DATETIME(3) NOT NULL,
    schedule_version BIGINT UNSIGNED NOT NULL DEFAULT 1,
    state VARCHAR(12) NOT NULL,
    UNIQUE KEY schedule_identity (user_id, schedule_key),
    KEY schedule_publish (state, trigger_at, id),
    CHECK (state IN ('PENDING', 'ENQUEUED', 'PROCESSED', 'CANCELED', 'EXPIRED'))
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

CREATE TABLE logical_notification (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT UNSIGNED NOT NULL,
    business_key VARBINARY(128) NOT NULL,
    source_kind VARCHAR(8) NOT NULL,
    source_id BIGINT UNSIGNED NOT NULL,
    occurrence_no BIGINT UNSIGNED NULL,
    cycle_no BIGINT UNSIGNED NULL,
    reminder_kind VARCHAR(16) NOT NULL,
    trigger_at DATETIME(3) NOT NULL,
    created_at DATETIME(3) NOT NULL,
    read_at DATETIME(3) NULL,
    dismissed_at DATETIME(3) NULL,
    UNIQUE KEY notification_once (user_id, business_key),
    KEY notification_inbox (user_id, created_at, id)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

CREATE TABLE push_subscription (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT UNSIGNED NOT NULL,
    session_id BINARY(16) NOT NULL,
    endpoint_hash BINARY(32) NOT NULL UNIQUE,
    endpoint VARCHAR(2048) NOT NULL,
    client_key VARBINARY(128) NOT NULL,
    auth_secret VARBINARY(64) NOT NULL,
    revoked_at DATETIME(3) NULL,
    KEY push_session (user_id, session_id, revoked_at)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

CREATE TABLE notification_delivery (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    notification_id BIGINT UNSIGNED NOT NULL,
    subscription_id BIGINT UNSIGNED NOT NULL,
    state VARCHAR(24) NOT NULL,
    attempt_count SMALLINT UNSIGNED NOT NULL DEFAULT 0,
    next_attempt_at DATETIME(3) NULL,
    claimed_at DATETIME(3) NULL,
    accepted_at DATETIME(3) NULL,
    received_at DATETIME(3) NULL,
    display_requested_at DATETIME(3) NULL,
    UNIQUE KEY delivery_once (notification_id, subscription_id),
    KEY delivery_retry (state, next_attempt_at, id),
    FOREIGN KEY (notification_id) REFERENCES logical_notification (id),
    FOREIGN KEY (subscription_id) REFERENCES push_subscription (id)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
