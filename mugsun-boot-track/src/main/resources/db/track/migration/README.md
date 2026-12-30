# 埋点库的迁移脚本

这个目录是埋点库的 Flyway 迁移脚本。埋点库是独立的数据源，只支持 PostgreSQL。

它和主库的迁移分开管理：

| 项目 | 主库 | 埋点库 |
| --- | --- | --- |
| 脚本前缀 | `V` | `T` |
| 脚本目录 | `db/migration` | `db/track/migration` |
| 由谁执行 | `spring.flyway` | `TrackFlywayConfig` |
| 迁移历史 | 记在主库里 | 记在埋点库里 |

应用启动时，`TrackFlywayConfig` 先检查埋点库是否存在，不存在就创建，然后执行迁移。迁移失败时应用不会启动。

把 `mugsun.track.flyway-enabled` 设为 `false`，可以跳过建库和迁移。这时埋点库要事先手工建好。

## 目录里有什么

| 迁移 | 内容 |
| --- | --- |
| `T1__baseline.sql` | 统一单基线。新库首先执行，升级库不得重跑（MySQL 结构对照目录为 `../migration-mysql/`） |
| `T4__track_event_timeline_index_partitions` | Java 迁移，在 `db.track.migration` 包里。给各个分区建时间线索引 |
| `T5__track_perf_indexes.sql` | 已发布的性能索引 |
| `T6__track_replay_block.sql` | 保存旧协议边界、扩展汇总键并创建分片表 |

手工安装按 **T1 → T4 → T5 → T6** 执行。T4 是 PostgreSQL 的 Java 分区索引迁移，关闭 Flyway 时按 `T4__track_event_timeline_index_partitions` 的适用条件执行等价操作，`CONCURRENTLY` 必须在事务外。MySQL 仅作结构对照，按 T1 → T5 → T6 核对，不支持写入。升级只补未执行版本，先暂停旧消费者和清理任务，核验分片表、预留状态列和清理标记，并确认 `track_replay.storage_key`、`track_replay_block.storage_key` 均支持 512 字符后再启动新版。

回放上线后，`block_state` 为 0 的预留暂不可见，1 表示已发布，2 表示回收中。清理任务每轮回收超过一天且未被上传事务锁定的预留。排查时应保留这些行及其对象坐标，避免手工清空登记。汇总行 `cleaning = 1` 后拒绝新块，逻辑删除后保留该标记，防止迟到重送重新开启回放。

各逻辑段前标有 `-- section: <名称>`：

| 逻辑段 | 内容 |
| --- | --- |
| `track-core-schema` | 埋点核心表结构与默认应用配置 |
| `track-stats-day-uv-backup` | 备份表 `track_stats_day_uv_backup`，用于历史 UV 重算备份 |
| `track-event-timeline-index` | 用户时间线用的两个索引，只建在父表上 |
| `track-error-issue` | 错误问题单表 `track_error_issue`，支持指派、解决和复发 |

T4 不在基线里。它不能在事务里执行，所以仍是单独的 Java 迁移，在基线之后执行。

## 规则

- 已发布的基线不可修改，后续改库统一新增 `Tn__说明.sql`。
- 新脚本的版本号取 `main` 上最大的号加 1。Java 迁移 T4 也占号，所以基线之后的第一个新脚本是 `T5`。

发布清单和主库共用，是仓库根目录的 `db/RELEASED-0.2.sha256`。

完整的规则、重建库的做法和合并脚本的用法，见主库迁移目录的说明：`mugsun-boot-core/src/main/resources/db/migration/README.md`。

### 原 T3 和 T4：时间线索引

基线里原 T3 那一段建两个索引：

| 索引 | 列 |
| --- | --- |
| `idx_event_user_ts_timeline` | `(app_key, user_id, ts, id)` |
| `idx_event_distinct_ts_timeline` | `(app_key, distinct_id, ts, id)` |

`track_event` 是按月分区的表。这一段用 `ON ONLY` 只在父表上建索引，这样不会锁住写入。

原 T1 那一段里的两个旧索引保留不动，它们的最后一列是 `received_at`：

- `idx_event_user_timeline`
- `idx_event_distinct_timeline`

T4 给各个分区补上索引。它不在事务里执行，启动时也不会同步给大分区建索引：

- 空的分区：先 `CREATE INDEX CONCURRENTLY`，再校验 `indisvalid`，最后 `ATTACH PARTITION`。
- 已有数据的分区：启动时跳过，由 `TrackTimelineIndexBackfillJob` 在低峰期后台补建。

T4 不会抛出异常，出问题时只记一条 WARN 日志。

后台补建由 `mugsun.track.timeline-index.backfill-enabled` 控制，默认打开。

## 对数据库连接的要求

埋点库的连接必须直连 PostgreSQL，或者走 PgBouncer 的 session 模式。

PgBouncer 的 transaction 模式不支持。

原因是这里用的都是会话级的锁：

- T4、后台补建和 `TrackPartitionJob` 共用下面这把锁。
- 埋点库的 Flyway 也用会话级的锁，对应的设置是 `postgresql.transactional.lock=false`。

```sql
SELECT pg_advisory_lock(hashtext('track_timeline_index'));
```

多个节点同时启动时，后启动的节点会等前一个节点迁移完。`lockRetryCount` 设成了 600，最多等 10 分钟左右。
