ALTER TABLE track_replay MODIFY COLUMN storage_key VARCHAR(512) COMMENT '对象存储首块对象键';
-- 清理标记随逻辑删除保留，迟到块不能重新打开过期会话。
ALTER TABLE track_replay ADD COLUMN cleaning SMALLINT NOT NULL DEFAULT 0;
-- 预留需同时检查活动会话和清理墓碑，不能仅依赖活动行局部唯一索引。
CREATE INDEX idx_replay_session_cleanup ON track_replay (session_id, cleaning);
-- 旧会话只有首块坐标和序号上界。保留升级前的推导范围，避免后续分段覆盖旧块或虚构缺失块。
ALTER TABLE track_replay ADD COLUMN legacy_last_seq INT NOT NULL DEFAULT -1;
UPDATE track_replay SET legacy_last_seq = last_seq WHERE is_deleted = 0 AND last_seq >= 0;

-- 空段只供旧协议使用。按块保存实际坐标，过期时随回放清理。
CREATE TABLE track_replay_block (
    app_key           VARCHAR(32)  NOT NULL,
    session_id        VARCHAR(36)  NOT NULL,
    segment_id        VARCHAR(64)  NOT NULL,
    block_seq         INT          NOT NULL,
    tenant_id         VARCHAR(12)  NOT NULL,
    first_event_ts    BIGINT       NOT NULL,
    storage_key       VARCHAR(512) NOT NULL,
    storage_platform  VARCHAR(64),
    storage_base_path VARCHAR(255),
    content_sha256    CHAR(64)     NOT NULL,
    -- 0 预留（暂不可读），1 已发布，2 超时回收中
    block_state       SMALLINT     NOT NULL DEFAULT 0,
    reserved_at       TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (app_key, session_id, segment_id, block_seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE INDEX idx_replay_block_pending ON track_replay_block (block_state, reserved_at);
