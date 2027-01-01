-- 分区父表上的唯一索引必须包含 received_at，子分区由 PostgreSQL 一并维护。
CREATE UNIQUE INDEX IF NOT EXISTS uk_track_event_app_id_received
    ON track_event (app_key, event_id, received_at);
ALTER TABLE track_event DROP CONSTRAINT IF EXISTS track_event_event_id_received_at_key;

CREATE UNIQUE INDEX IF NOT EXISTS uk_track_session_app_sid_active
    ON track_session (app_key, session_id) WHERE is_deleted = 0;
DROP INDEX IF EXISTS uk_track_session_sid;

CREATE UNIQUE INDEX IF NOT EXISTS uk_track_replay_app_sid_active
    ON track_replay (app_key, session_id) WHERE is_deleted = 0;
DROP INDEX IF EXISTS uk_replay_session;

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
    due_at            TIMESTAMP NOT NULL
);
CREATE INDEX idx_track_sourcemap_gc_due ON track_sourcemap_gc (due_at, id);
