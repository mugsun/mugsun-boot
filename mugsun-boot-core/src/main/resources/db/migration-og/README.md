# openGauss 的迁移脚本

本目录用于 openGauss 5.1 / 6.0 主库，版本号与 [PostgreSQL 脚本](../migration/README.md)一致。
下方示例使用 openGauss-lite 5.1。

新库按 **V1 → V18 → V19 → V20 → V21** 手工执行下方五份 SQL，跳过 PostgreSQL 的 V17 Java 迁移。
升级时根据部署记录只补未执行的版本。每份脚本执行成功后记录版本，切勿重跑基线。

各段最初由 `scripts/pg_to_opengauss.py` 按 5.1 的 SQL 参考从 PostgreSQL 脚本改写而来。

不要为了适配 openGauss 去改 PostgreSQL 的原脚本。

> [!WARNING]
> 必须设置 `spring.flyway.enabled=false`，用 `DBCOMPATIBILITY 'PG'` 建库，再用 `gsql` 手工迁移。

## 为什么不能用 Flyway

社区版 Flyway 的 PostgreSQL 插件在恢复连接时会发送 `SET ROLE`。openGauss 要求这条语句带密码，于是报错：

```text
Invalid username/password, set role denied
```

结果是 `flyway_schema_history` 建不出来，一个迁移都不会执行。

只修改 `spring.flyway.locations` 无法禁用 Flyway。关闭后无需手工写入 `flyway_schema_history`。

## 执行脚本

镜像用 `enmotech/opengauss-lite:5.1.0`，启动容器时要加 `--privileged`。

不要用企业版的 `enmotech/opengauss:5.0.0`。

先建一个 PG 兼容的库。默认建出来的库是 Oracle 兼容的，脚本在里面会失败：

```sql
CREATE DATABASE mugsun DBCOMPATIBILITY 'PG';
```

再按顺序执行基线和增量。下面的例子里，容器的端口映射到了宿主机的 15432，端口和账号请按你的环境替换：

```bash
OG=mugsun-boot-core/src/main/resources/db/migration-og

set -e
gsql -d mugsun -U gaussdb -h 127.0.0.1 -p 15432 -f $OG/V1__baseline.sql -1 -v ON_ERROR_STOP=1
gsql -d mugsun -U gaussdb -h 127.0.0.1 -p 15432 -f $OG/V18__dba_perf_indexes.sql -1 -v ON_ERROR_STOP=1
gsql -d mugsun -U gaussdb -h 127.0.0.1 -p 15432 -f $OG/V19__tenant_audit_chain.sql -1 -v ON_ERROR_STOP=1
gsql -d mugsun -U gaussdb -h 127.0.0.1 -p 15432 -f $OG/V20__gis_feature_digest.sql -1 -v ON_ERROR_STOP=1
gsql -d mugsun -U gaussdb -h 127.0.0.1 -p 15432 -f $OG/V21__phase4_security_ai_hardening.sql -1 -v ON_ERROR_STOP=1
```

`-1 -v ON_ERROR_STOP=1` 两个参数都要带。

`-1` 让整个文件在一个事务里执行，`ON_ERROR_STOP=1` 让 gsql 遇到错误就停下。

上线前核对 V20 的 `gis_layer.source_digest`、`gis_layer.feature_digest`，
以及 V21 的 `sys_user.session_epoch`、`ai_bill.request_id` 等字段。

> [!NOTE]
> 合并之前各个脚本是分开执行的，每个文件一个事务。合并以后整个基线在一个事务里执行，这种执行方式还没有在 openGauss 上实测过。目前只核对过各段和原来的脚本逐字相同。

### 已经执行过旧脚本的库

openGauss 不记迁移历史。合并之前按版本号执行完全部脚本的库，执行过的语句和基线相同，不用重建，也不要再执行基线。

旧脚本执行不完整时，先备份并核对结构。需要重建的库按上面的完整顺序迁移。

### 原 V8 那一段

openGauss-lite 5.1 不支持 `ADD COLUMN IF NOT EXISTS`。

基线里原 V8 那一段已经改用 DO 块，加列之前先查 `information_schema.columns`，写法和原 V9、V10 两段一样。

仓库根目录下的 `scripts/og/V8_oper_log_chain_guard_lite.sql` 和这一段含义相同。执行了基线，就不用再执行它。

## 规则

- 已发布的基线与迁移脚本不可修改，后续改库统一新增同号 `Vn__*.sql`。
- 脚本里不能出现 `ADD COLUMN IF NOT EXISTS`。

新版本可用 `scripts/pg_to_opengauss.py` 辅助转换，人工复核后保留独立的增量文件。
见[迁移维护规则](../migration/README.md#迁移维护规则)。

以下检查用于避免不兼容的加列语法。

- 从 PostgreSQL 脚本重新转换时，转换器会把这种语法改成 DO 块。
- `scripts/ci/test_og_migration_ban.py` 会扫描这个目录里的脚本。
- `OpenGaussMigrationBanTest` 做同样的检查。

### 版本号

openGauss 不走 Flyway，版本号仍然和 PostgreSQL、达梦的保持一致。

基线之后的第一个新脚本是 `V18`，原因见 PostgreSQL 目录的说明。

版本号只增不补。中间跳号是正常的，不要回填空号。

### GIS、AI 与埋点

- 原生空间表 `gis_feature` 仅用于 PostgreSQL + PostGIS。openGauss 不建该表，空间查询走应用层。
  V20 更新 `gis_layer`，仍须执行。
- openGauss 的 `ai_kb_vector` 没有 `embedding` 列。要用内置向量检索，
  请在 PostgreSQL 上先安装并启用 pgvector，再运行 V1。
- 不能复用 openGauss 主库写入埋点。将 `TRACK_JDBC_URL` 指向独立 PostgreSQL 库 `mugsun_track`，
  或设置 `mugsun.track.enabled=false` 关闭埋点。

## 为什么目录和 migration 并列

目录是 `db/migration-og`，没有放在 `db/migration` 下面。

Flyway 默认会递归扫描 `db/migration/**`，放在里面会被当成 PostgreSQL 的迁移扫到。

## 和 PostgreSQL 脚本的差别

| PostgreSQL 的写法 | 这里的写法 |
| --- | --- |
| `ON CONFLICT DO NOTHING` | `ON DUPLICATE KEY UPDATE NOTHING` |
| `ADD COLUMN IF NOT EXISTS` | 列已经在 `CREATE TABLE` 里时，删掉整句。否则改成查 `information_schema` 的 DO 块 |
| 带 `WHERE` 的部分索引 | 去掉 `WHERE`。带 `IS NOT NULL` 条件的唯一索引降为普通索引 |
| `WHERE is_deleted = 0` 的部分唯一索引 | 写成表达式唯一索引（基线里原 V7 那一段），见下文 |
| PostGIS 和 pgvector | 不创建 `gis_feature` 表或 `ai_kb_vector.embedding` 列 |

### 唯一索引

每个键列都包一层：

```sql
CASE WHEN is_deleted = 0 THEN 列 END
```

已删除的行整组键都是 NULL，不参与唯一约束。

不要写成 `(列, is_deleted)`。那样同一个键删除两次就会冲突。

2026 年 10 月 18 日实测过，openGauss-lite 5.1 也支持部分唯一索引。这里仍然用表达式索引，是为了和达梦的写法一致。
