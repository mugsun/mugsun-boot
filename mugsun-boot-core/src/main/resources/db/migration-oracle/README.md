# Oracle 23c（19c+/23ai 兼容）主库迁移脚本

本目录适用于 Oracle 23c（兼容 19c / 21c / 23ai），迁移版本与其他五套主库方言一致。

## 主库迁移顺序

新库手工执行顺序为 **V1 → V18 → V19 → V20 → V21**。升级时核对迁移记录，只补未执行的版本。
Oracle 跳过 PostgreSQL 的 V17 Java 迁移。即使未启用 GIS 或 AI，也要执行 V20 和 V21。

| SQL 文件 | 作用 |
| --- | --- |
| `V1__baseline.sql` | 创建基线表并写入初始数据 |
| `V18__dba_perf_indexes.sql` | 补充高频查询索引 |
| `V19__tenant_audit_chain.sql` | 按租户维护操作日志审计链 |
| `V20__gis_feature_digest.sql` | 为 `gis_layer` 增加 `source_digest` 和 `feature_digest` |
| `V21__phase4_security_ai_hardening.sql` | 增加会话版本、通知租约和 AI 请求幂等约束，调整计费精度 |

## 打包与启动

```bash
# 带 Oracle JDBC 驱动（ojdbc11）与 Flyway Oracle 插件打包
./mvnw -pl mugsun-boot-server -am -Poracle package -DskipTests

# 连接空 Oracle 23c PDB，由 Flyway 按版本执行本目录全部迁移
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
- **GIS** 仅在 PostgreSQL + PostGIS 上使用原生空间表 `gis_feature`。本方言不建该表，
  空间查询走应用层。V20 更新 `gis_layer`，仍须执行。
- **AI** 的 `ai_kb_vector` 不含 `embedding` 列。要用内置向量检索，
  请在 PostgreSQL 上先安装并启用 pgvector，再运行 V1。
- **埋点** 不能复用 Oracle 主库写入埋点。启用时将 `TRACK_JDBC_URL`
  指向独立 PostgreSQL 库 `mugsun_track`，否则设置 `mugsun.track.enabled=false`。

## 维护迁移

新增版本时可用 `scripts/pg_to_oracle.py` 辅助转换，再人工复核。手工调整的新脚本保留
`-- pg2oracle: manual` 标记。已发布的基线和增量脚本不可改写。
