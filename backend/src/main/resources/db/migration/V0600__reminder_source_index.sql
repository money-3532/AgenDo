ALTER TABLE reminder_schedule ADD INDEX schedule_source (user_id, source_kind, source_id, id);
