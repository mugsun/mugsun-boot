# Oracle 23c（19c+/23ai 兼容）主库迁移脚本

本目录由 `scripts/pg_to_oracle.py` 从 `db/migration` 确定性转换而来，面向 Oracle 23c（同时兼容 Oracle 19c / 21c / 23ai）主库运行，版本号与 PostgreSQL / 达梦 / openGauss / MySQL 8 / SQL Server 2022 六方言严格同号对齐。

## 包含的迁移脚本

| 版本 | 文件 | 说明 |
| --- | --- | --- |
| `V1` | `V1__baseline.sql` | 统一单基线（含全部 109 张主库平台表与演示表、`sys_user_mfa`、`sys_user` 盲索引列、`sys_oss` 扩展列、255 口令/密文列宽与全部高频复合索引） |

## 打包与启动

```bash
# 带 Oracle JDBC 驱动（ojdbc11）与 Flyway Oracle 插件打包
./mvnw -pl mugsun-boot-server -am -Poracle package -DskipTests

# 连接干净 Oracle 23c PDB，由 Flyway 自动执行 V1__baseline.sql
java -jar mugsun-boot-server/target/mugsun-boot.jar \
  --spring.profiles.active=dev \
  --spring.flyway.locations=classpath:db/migration-oracle \
  --mugsun.track.enabled=false \
  --mybatis-flex.datasource.primary.url='jdbc:oracle:thin:@//127.0.0.1:1521/FREEPDB1' \
  --mybatis-flex.datasource.primary.username=MUGSUN \
  --mybatis-flex.datasource.primary.password="$MUGSUN_DB_PASSWORD"
```

## 与 PostgreSQL 方言的关键差异

- **数据类型与默认值顺序**：`BIGINT` → `NUMBER(19)`、`INT` → `NUMBER(10)`、`SMALLINT` → `NUMBER(5)`、`BOOLEAN` → `NUMBER(1)`、`VARCHAR(n)` → `VARCHAR2(n)`、`TEXT`/`JSON`/`JSONB` → `CLOB`、`BYTEA` → `BLOB`、`DOUBLE PRECISION` → `BINARY_DOUBLE`、`now()` → `SYSTIMESTAMP`；列定义严格遵循 Oracle `DEFAULT ... NOT NULL` 顺序。
- **软删除唯一约束**：Oracle 不支持 `WHERE is_deleted = 0` 部分索引，统一转换为函数唯一索引 `CASE WHEN is_deleted = 0 THEN col END`。Oracle 将空串 `''` 等价于 `NULL`，因此 `uk_user_tenant_phone` 采用 `CASE WHEN is_deleted = 0 AND phone IS NOT NULL THEN ... END`，在逻辑删除后或手机号为空时互不冲突。
- **DDL 与保留字约定**：
  - `CREATE TABLE` / `CREATE [UNIQUE] INDEX` 均不带 `IF NOT EXISTS`；`ALTER TABLE ... ADD` 不带 `COLUMN` 关键字；`ALTER COLUMN ... TYPE` 转为 `MODIFY`。
  - 自有业务表零保留字列名（已统一更名为 `file_size`/`access_level`/`region_level`/`oss_domain`/`change_type`/`msg_type`，由 `SqlReservedWordGuardTest` 守卫），不再依赖双引号硬扛。
  - `ON CONFLICT DO NOTHING` 转为 `INSERT ... SELECT ... FROM (... FROM DUAL) v WHERE NOT EXISTS (...)`；`LIMIT 1` 转为 `FETCH FIRST 1 ROWS ONLY`。
- **PostGIS / pgvector 扩展段**：不建 `gis_feature`（GIS 空间查询自动回落应用层），`ai_kb_vector` 建无向量列元数据表（AI 知识库检索回落关键词或外置 Milvus）。
- **埋点库（`mugsun-boot-track`）**：埋点独立数据源仍建议使用 PostgreSQL（或 MySQL 8 适配路径），Oracle 主库部署时关闭 `--mugsun.track.enabled=false` 或指向独立埋点库。

## 重新生成与手工覆盖

```bash
python3 scripts/pg_to_oracle.py
```

如需对特定版本脚本手工微调，在文件首部保留 `-- pg2oracle: manual` 标记，再次运行转换脚本时会自动跳过该文件。
