-- T5__track_perf_indexes.sql (PostgreSQL)
-- 支撑 TrackEventCleanJob 对 track_event_dedup 按 received_at 分批删除（消除排序全表扫）与回放/会话时间清理
CREATE INDEX IF NOT EXISTS idx_track_dedup_received ON track_event_dedup (received_at, id);
CREATE INDEX IF NOT EXISTS idx_track_replay_time    ON track_replay (start_time, id) WHERE is_deleted = 0;
CREATE INDEX IF NOT EXISTS idx_track_session_time   ON track_session (start_time, id) WHERE is_deleted = 0;
