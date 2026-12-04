ALTER TABLE relation
    DROP CHECK relation_chk_1,
    MODIFY left_kind VARCHAR(16) NOT NULL,
    MODIFY right_kind VARCHAR(16) NOT NULL,
    ADD CONSTRAINT relation_endpoint_pair CHECK (
        (left_kind = 'TODO' AND right_kind IN ('CALENDAR','CALENDAR_EVENT','CALENDAR_SERIES','NOTE','ASSET'))
        OR (left_kind IN ('CALENDAR','CALENDAR_EVENT','CALENDAR_SERIES') AND right_kind IN ('NOTE','ASSET'))
    );

ALTER TABLE relation_missing
    MODIFY object_kind VARCHAR(16) NOT NULL,
    MODIFY former_target_kind VARCHAR(16) NOT NULL;

UPDATE relation AS r
LEFT JOIN calendar_event AS endpoint ON endpoint.user_id=r.user_id AND endpoint.id=r.left_id
SET r.left_kind=IF(endpoint.is_anchor,'CALENDAR_SERIES','CALENDAR_EVENT')
WHERE r.left_kind='CALENDAR';

UPDATE relation AS r
LEFT JOIN calendar_event AS endpoint ON endpoint.user_id=r.user_id AND endpoint.id=r.right_id
SET r.right_kind=IF(endpoint.is_anchor,'CALENDAR_SERIES','CALENDAR_EVENT')
WHERE r.right_kind='CALENDAR';

UPDATE relation_missing AS r
LEFT JOIN calendar_event AS endpoint ON endpoint.user_id=r.user_id AND endpoint.id=r.object_id
SET r.object_kind=IF(endpoint.is_anchor,'CALENDAR_SERIES','CALENDAR_EVENT')
WHERE r.object_kind='CALENDAR';
