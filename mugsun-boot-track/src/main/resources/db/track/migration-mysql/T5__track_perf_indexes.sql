-- pg2mysql: manual
-- T5__track_perf_indexes.sql (MySQL 8.0+/8.4)
-- 支撑 TrackEventCleanJob 对 track_event_dedup 按 received_at 分批删除与回放/会话时间清理
CREATE INDEX idx_track_dedup_received ON track_event_dedup (received_at, id);
CREATE INDEX idx_track_replay_time    ON track_replay (start_time, is_deleted, id);
CREATE INDEX idx_track_session_time   ON track_session (start_time, is_deleted, id);
