# MUGSUN 五大数据库生产调优模板

本目录沉淀了 MUGSUN 千万级（L3）压测验证过的五大数据库生产级参数基线，均在 **严格 ACID 持久化开启**（PG/openGauss/Kingbase `synchronous_commit=on`，MySQL `innodb_flush_log_at_trx_commit=1` + `sync_binlog=1`）前提下给出：

| 文件 | 数据库 | 适用架构 |
|---|---|---|
| `postgresql-16.conf` | PostgreSQL 16 (PostGIS + pgvector) | x86_64 / ARM64 |
| `mysql-8.4.cnf` | MySQL 8.4 (InnoDB) | x86_64 / ARM64 |
| `opengauss-6.0.conf` | openGauss 6.0 | 信创 ARM64 / x86_64 |
| `dm8.ini` | 达梦 DM8 | 信创 ARM64 / x86_64 |
| `kingbase-v8.conf` | 人大金仓 KingbaseES | 信创 ARM64 / x86_64 |

## 应用层配套建议（JVM + HikariCP + Java 21 虚拟线程）

- **JVM**：`-Xms2g -Xmx4g -XX:+UseZGC -XX:+ZGenerational`（或 G1GC），并开启 `-Djdk.tracePinnedThreads=full` 巡检零 Pin。
- **HikariCP**：单实例 `maximum-pool-size = 32 ~ 64`（遵循 `core * 2 ~ 4` 原则，严禁盲目设成 500 导致数据库上下文切换雪崩）。
- **分页与导出**：大表查询优先使用覆盖复合索引 + 延迟关联深分页（`V1__baseline.sql`），大批量导出采用 Keyset Seek 游标分批流式写盘。
