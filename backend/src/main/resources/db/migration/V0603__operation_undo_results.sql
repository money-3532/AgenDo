ALTER TABLE operation ADD COLUMN undo_can_close BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE operation_undo_step (
    operation_id BINARY(16) NOT NULL,
    plan_version INT UNSIGNED NOT NULL,
    undo_batch INT UNSIGNED NOT NULL,
    step_no INT UNSIGNED NOT NULL,
    execution_order INT UNSIGNED NOT NULL,
    state VARCHAR(8) NOT NULL DEFAULT 'PENDING',
    reason_code VARCHAR(32) NULL,
    PRIMARY KEY (operation_id, plan_version, undo_batch, step_no),
    UNIQUE KEY undo_execution_order (operation_id, undo_batch, execution_order),
    FOREIGN KEY (operation_id, plan_version, step_no) REFERENCES operation_step (operation_id, plan_version, step_no),
    CHECK (state IN ('PENDING', 'FAILED', 'SKIPPED'))
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

INSERT INTO operation_undo_step (operation_id, plan_version, undo_batch, step_no, execution_order)
SELECT reversed.operation_id, reversed.plan_version, reversed.confirmation_batch, reversed.step_no,
       ROW_NUMBER() OVER (PARTITION BY reversed.operation_id, reversed.confirmation_batch ORDER BY forward.change_seq DESC)
FROM execution_receipt reversed
JOIN execution_receipt forward ON forward.operation_id=reversed.operation_id AND forward.plan_version=reversed.plan_version
    AND forward.step_no=reversed.step_no AND forward.direction='FORWARD'
WHERE reversed.direction='REVERSE' AND reversed.committed_at IS NOT NULL;
