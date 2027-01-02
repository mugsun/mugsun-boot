# SQL Server 2022 主库迁移脚本

本目录适用于 Microsoft SQL Server 2022（T-SQL），迁移版本与其他五套主库方言一致。

## 主库迁移顺序

新库手工执行顺序为 **V1 → V18 → V19 → V20 → V21**。升级时核对迁移记录，只补未执行的版本。
SQL Server 跳过 PostgreSQL 的 V17 Java 迁移。即使未启用 GIS 或 AI，也要执行 V20 和 V21。

| SQL 文件 | 作用 |
| --- | --- |
| `V1__baseline.sql` | 创建基线表并写入初始数据 |
| `V18__dba_perf_indexes.sql` | 补充高频查询索引 |
| `V19__tenant_audit_chain.sql` | 按租户维护操作日志审计链 |
| `V20__gis_feature_digest.sql` | 为 `gis_layer` 增加 `source_digest` 和 `feature_digest` |
| `V21__phase4_security_ai_hardening.sql` | 增加会话版本、通知租约和 AI 请求幂等约束，调整计费精度 |

## 打包与启动

```bash
# 带 SQL Server JDBC 驱动（mssql-jdbc）与 Flyway SQL Server 插件打包
./mvnw -pl mugsun-boot-server -am -Psqlserver package -DskipTests

# 连接空 SQL Server 2022 数据库，由 Flyway 按版本执行本目录全部迁移
java -jar mugsun-boot-server/target/mugsun-boot.jar \
  --spring.profiles.active=dev \
  --spring.flyway.locations=classpath:db/migration-sqlserver \
  --mugsun.track.enabled=false \
  --mybatis-flex.datasource.primary.url='jdbc:sqlserver://127.0.0.1:1433;databaseName=mugsun;encrypt=true;trustServerCertificate=true' \
  --mybatis-flex.datasource.primary.username=mugsun \
  --mybatis-flex.datasource.primary.password="$MUGSUN_DB_PASSWORD"
```

> 生产环境请配置受信任 TLS 证书并将 `trustServerCertificate=false`。

## 与 PostgreSQL 方言的关键差异

- **数据类型与字面量**：
  - `VARCHAR(n)` → `NVARCHAR(n)`、`TEXT`/`JSON`/`JSONB` → `NVARCHAR(MAX)`、`bpchar(n)` → `NCHAR(n)`、`BYTEA` → `VARBINARY(MAX)`、`DOUBLE PRECISION` → `FLOAT`、`BOOLEAN` → `BIT`。
  - `TIMESTAMP`/`TIMESTAMPTZ` → `DATETIME2`（SQL Server 中 `TIMESTAMP` 为二进制行版本 `ROWVERSION`，禁止用作时间类型）；`now()` → `SYSDATETIME()`；`DATE 'YYYY-MM-DD'` → `CAST('YYYY-MM-DD' AS DATE)`。
  - 含非 ASCII 字符（中文）的种子字符串自动加 `N'...'` 前缀，确保在任意排序规则（含默认 `SQL_Latin1_General_CP1_CI_AS`）下写入 `NVARCHAR` 无乱码。
- **软删除唯一约束**：SQL Server 2022 原生支持筛选唯一索引 `CREATE UNIQUE INDEX ... WHERE is_deleted = 0`，直接保留与 PostgreSQL 一致的语义；针对可空列唯一索引 `uk_oper_log_chain_prev` 额外附加 `WHERE chain_prev IS NOT NULL`，避免 SQL Server 非筛选唯一索引仅允许单个 `NULL` 的限制。
- **幂等 DDL 与批处理分隔**：
  - `CREATE TABLE` 使用 `IF OBJECT_ID(N'dbo.<table>', N'U') IS NULL` 守卫；`ALTER TABLE <table> ADD <col>` 不带 `COLUMN` 关键字并用 `IF COL_LENGTH(N'dbo.<table>', N'<col>') IS NULL` 守卫；关键 DDL 后附 `GO` 批处理分隔符，防止同批次内后续 `UPDATE`/`CREATE INDEX` 触发编译期 `Msg 207`。
  - `DROP INDEX` 统一补全 `ON <table>`；`ON CONFLICT DO NOTHING` 转为 `INSERT ... SELECT ... FROM (VALUES ...) AS v(...) WHERE NOT EXISTS (...)`；`LIMIT 1` 转为 `SELECT TOP 1`。
- **GIS** 仅在 PostgreSQL + PostGIS 上使用原生空间表 `gis_feature`。本方言不建该表，
  空间查询走应用层。V20 更新 `gis_layer`，仍须执行。
- **AI** 的 `ai_kb_vector` 不含 `embedding` 列。要用内置向量检索，
  请在 PostgreSQL 上先安装并启用 pgvector，再运行 V1。
- **埋点** 不能复用 SQL Server 主库写入埋点。启用时将 `TRACK_JDBC_URL`
  指向独立 PostgreSQL 库 `mugsun_track`，否则设置 `mugsun.track.enabled=false`。

## 维护迁移

新增版本时可用 `scripts/pg_to_sqlserver.py` 辅助转换，再人工复核。手工调整的新脚本保留
`-- pg2sqlserver: manual` 标记。已发布的基线和增量脚本不可改写。
