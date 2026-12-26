# SQL Server 2022 主库迁移脚本

本目录由 `scripts/pg_to_sqlserver.py` 从 `db/migration` 确定性转换而来，面向 Microsoft SQL Server 2022（T-SQL）主库运行，版本号与 PostgreSQL / 达梦 / openGauss / MySQL 8 / Oracle 23c 六方言严格同号对齐。

## 包含的迁移脚本

| 版本 | 文件 | 说明 |
| --- | --- | --- |
| `V1` | `V1__baseline.sql` | 统一单基线（含全部 109 张主库平台表与演示表、`sys_user_mfa`、`sys_user` 盲索引列、`sys_oss` 扩展列、255 口令/密文列宽与全部高频复合索引） |

## 打包与启动

```bash
# 带 SQL Server JDBC 驱动（mssql-jdbc）与 Flyway SQL Server 插件打包
./mvnw -pl mugsun-boot-server -am -Psqlserver package -DskipTests

# 连接干净 SQL Server 2022 数据库，由 Flyway 自动执行 V1__baseline.sql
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
- **PostGIS / pgvector 扩展段**：不建 `gis_feature`（GIS 空间查询回落应用层），`ai_kb_vector` 建无向量列元数据表（AI 知识库检索回落关键词或外置 Milvus）。
- **埋点库（`mugsun-boot-track`）**：埋点独立数据源仍建议使用 PostgreSQL（或 MySQL 8 适配路径），SQL Server 主库部署时关闭 `--mugsun.track.enabled=false` 或指向独立埋点库。

## 重新生成与手工覆盖

```bash
python3 scripts/pg_to_sqlserver.py
```

如需对特定版本脚本手工微调，在文件首部保留 `-- pg2sqlserver: manual` 标记，再次运行转换脚本时会自动跳过该文件。
