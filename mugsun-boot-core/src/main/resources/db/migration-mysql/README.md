# MySQL 8.0 / 8.4 主库迁移脚本

本目录适用于 MySQL 8.0.13+ / 8.4 LTS，迁移版本与其他五套主库方言一致。

## 主库迁移顺序

新库手工执行顺序为 **V1 → V18 → V19 → V20 → V21**。升级时核对迁移记录，只补未执行的版本。
MySQL 跳过 PostgreSQL 的 V17 Java 迁移。即使未启用 GIS 或 AI，也要执行 V20 和 V21。

| SQL 文件 | 作用 |
| --- | --- |
| `V1__baseline.sql` | 创建基线表并写入初始数据 |
| `V18__dba_perf_indexes.sql` | 补充高频查询索引 |
| `V19__tenant_audit_chain.sql` | 按租户维护操作日志审计链 |
| `V20__gis_feature_digest.sql` | 为 `gis_layer` 增加 `source_digest` 和 `feature_digest` |
| `V21__phase4_security_ai_hardening.sql` | 增加会话版本、通知租约和 AI 请求幂等约束，调整计费精度 |

## 打包与启动

```bash
# 带 MySQL 驱动与 Flyway MySQL 支持打包
./mvnw -pl mugsun-boot-server -am -Pmysql package -DskipTests

# 连接空 MySQL 8 库，由 Flyway 按版本执行本目录全部迁移
java -jar mugsun-boot-server/target/mugsun-boot.jar \
  --spring.profiles.active=dev \
  --spring.flyway.locations=classpath:db/migration-mysql \
  --mugsun.track.enabled=false \
  --mybatis-flex.datasource.primary.url='jdbc:mysql://127.0.0.1:3306/mugsun?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true&useSSL=false' \
  --mybatis-flex.datasource.primary.username=mugsun \
  --mybatis-flex.datasource.primary.password="$MUGSUN_DB_PASSWORD"
```

## 与 PostgreSQL 方言的关键差异

- **软删除唯一约束**：MySQL 不支持 `WHERE is_deleted = 0` 部分索引，全部转为 MySQL 8 函数唯一索引 `((CASE WHEN is_deleted = 0 THEN col END))`，逻辑删除后允许重建同名记录。
- **GIS** 仅在 PostgreSQL + PostGIS 上使用原生空间表 `gis_feature`。本方言不建该表，
  空间查询走应用层。V20 更新 `gis_layer`，仍须执行。
- **AI** 的 `ai_kb_vector` 不含 `embedding` 列。要用内置向量检索，
  请在 PostgreSQL 上先安装并启用 pgvector，再运行 V1。
- **埋点** MySQL 埋点脚本仅用于结构对照，当前不支持写入。启用时将 `TRACK_JDBC_URL`
  指向独立 PostgreSQL 库 `mugsun_track`，否则设置 `mugsun.track.enabled=false`。
