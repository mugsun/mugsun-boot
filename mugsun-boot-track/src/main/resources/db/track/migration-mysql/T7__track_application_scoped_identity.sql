ALTER TABLE track_event
    DROP INDEX uk_track_event_id_received,
    ADD UNIQUE INDEX uk_track_event_app_id_received (app_key, event_id, received_at);

-- 沿用基线的函数索引，已删除行的两个索引表达式均为 NULL。
ALTER TABLE track_session
    DROP INDEX uk_track_session_sid,
    ADD UNIQUE INDEX uk_track_session_app_sid_active (
        (CASE WHEN is_deleted = 0 THEN app_key END),
        (CASE WHEN is_deleted = 0 THEN session_id END)
    );

ALTER TABLE track_replay
    DROP INDEX uk_replay_session,
    ADD UNIQUE INDEX uk_track_replay_app_sid_active (
        (CASE WHEN is_deleted = 0 THEN app_key END),
        (CASE WHEN is_deleted = 0 THEN session_id END)
    );

-- 同一分片重新认领时更换持有者。旧任务不能发布或取消新预留。
ALTER TABLE track_replay_block ADD COLUMN claim_id BIGINT;

-- 发布事务同时撤销新对象预留、登记旧对象回收任务。回收失败可按原坐标重试。
ALTER TABLE track_sourcemap ADD COLUMN content_sha256 CHAR(64);
CREATE TABLE track_sourcemap_gc (
    id                BIGINT PRIMARY KEY,
    storage_platform  VARCHAR(64) NOT NULL,
    storage_base_path VARCHAR(255) NOT NULL,
    storage_key       VARCHAR(512) NOT NULL,
    gc_state          SMALLINT NOT NULL,
    due_at            DATETIME(6) NOT NULL
);
CREATE INDEX idx_track_sourcemap_gc_due ON track_sourcemap_gc (due_at, id);
