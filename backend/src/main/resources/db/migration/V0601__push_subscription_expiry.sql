ALTER TABLE push_subscription ADD COLUMN expires_at DATETIME(3) NULL AFTER auth_secret;
