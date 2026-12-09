ALTER TABLE operation
    ADD COLUMN undo_batch INT UNSIGNED NOT NULL DEFAULT 0,
    ADD COLUMN undo_fingerprint BINARY(32) NULL,
    ADD COLUMN undo_confirmation_revision BIGINT UNSIGNED NULL;
