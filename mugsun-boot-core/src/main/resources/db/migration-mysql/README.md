# MySQL 8.0 / 8.4 主库迁移脚本

本目录与 `db/migration` 严格等价，面向 MySQL 8.0.13+ / 8.4 LTS 主库运行。目录里只有单基线 `V1__baseline.sql`，全新安装只执行这一个文件。

## 打包与启动

```bash
# 带 MySQL 驱动与 Flyway MySQL 支持打包
./mvnw -pl mugsun-boot-server -am -Pmysql package -DskipTests

# 连接干净 MySQL 8 库，由 Flyway 自动执行 V1__baseline.sql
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
- **PostGIS / pgvector 扩展段**：不建 `gis_feature`（GIS 空间查询自动回落应用层），`ai_kb_vector` 建无向量列元数据表（AI 知识库检索自动回落关键词或外置 Milvus）。
- **埋点库（`mugsun-boot-track`）**：埋点库独立数据源仍推荐使用 PostgreSQL，MySQL 主库部署时关闭 `--mugsun.track.enabled=false` 或指向独立 PG 埋点库。
