# 达梦的迁移脚本

这个目录是主库迁移脚本的达梦版本，用达梦的 Oracle 语法编写。版本号和含义与 [`../migration/`](../migration/README.md) 里的 PostgreSQL 脚本一一对应。

新库的 SQL 顺序为 **V1 → V18 → V19 → V20 → V21**。手工部署时按此清单核对，
由下方的 Flyway 达梦适配器执行，勿用 disql 逐条导入。升级库只补未执行的版本。
达梦跳过 PostgreSQL 的 V17 Java 迁移。

| SQL 文件 | 作用 |
| --- | --- |
| `V1__baseline.sql` | 创建基线表并写入初始数据 |
| `V18__dba_perf_indexes.sql` | 补充高频查询索引 |
| `V19__tenant_audit_chain.sql` | 按租户维护操作日志审计链 |
| `V20__gis_feature_digest.sql` | 为 `gis_layer` 增加 `source_digest` 和 `feature_digest` |
| `V21__phase4_security_ai_hardening.sql` | 增加会话版本、通知租约和 AI 请求幂等约束，调整计费精度 |

基线各段以 `-- section: <名称>` 标记，最初由 `scripts/pg_to_dm.py` 转换后在达梦实例上分段校验。

> [!NOTE]
> 合并成一个文件以后，基线还没有在达梦实例上整体执行过。目前只核对过各段和原来的脚本逐字相同。

## 启用

```yaml
spring:
  datasource:
    url: jdbc:dm://<host>:5236?schema=MUGSUN
    username: MUGSUN
    password: <密码>
  flyway:
    enabled: true
    locations: classpath:db/migration-dm
```

打包时加上 `dameng` 这个 Profile：

```bash
mvn -Pfull,dameng package -DskipTests
```

它会带上达梦的 JDBC 驱动和 `db-migration-dameng-flyway`。社区版的 Flyway 不认识达梦，要靠后者才能执行迁移。

有两件事不要做：

- JDBC 地址不要加 `compatibleMode=oracle`。
- 不要用 disql 手工执行这些脚本。

## 规则

- 已发布的基线与迁移脚本不可修改，后续改库统一新增同号 `Vn__*.sql`。
- 手工改过的脚本要保留 `-- pg2dm: manual` 这一行。带这个标记的文件，`pg_to_dm.py` 再运行时不会覆盖。

只对新增版本使用转换器，人工复核后保留独立的增量文件。详见[迁移维护规则](../migration/README.md#迁移维护规则)
和仓库根目录的 `db/RELEASED-0.2.sha256`。

### 版本号

版本号和 PostgreSQL 的相同。基线之后的第一个新脚本是 `V18`，原因见 PostgreSQL 目录的说明。

版本号只增不补。中间跳号是正常的，不要回填空号。

库里已经执行过更高的版本时，再遇到低版本的新脚本，Flyway 的默认校验会拒绝启动。

### 已有的库要重建

用合并之前的脚本建的库，迁移历史和现在的基线对不上，Flyway 校验会失败。这些库不能原地升级，要重建。

### GIS、AI 与埋点

- 原生空间表 `gis_feature` 仅用于 PostgreSQL + PostGIS。达梦不建该表，空间查询走应用层。
  V20 更新 `gis_layer`，仍须执行。
- `ai_kb_vector` 没有 `embedding` 列。要用内置向量检索，
  请在 PostgreSQL 上先安装并启用 pgvector，再运行 V1。
- 不能复用达梦主库写入埋点。将 `TRACK_JDBC_URL` 指向独立 PostgreSQL 库 `mugsun_track`，
  或设置 `mugsun.track.enabled=false` 关闭埋点。

## 为什么目录和 migration 并列

目录是 `db/migration-dm`，没有放在 `db/migration/dm` 下面。

Flyway 默认会递归扫描 `db/migration/**`，放在里面会和 PostgreSQL 的脚本冲突。

## 编写约定

| 内容 | 这里的写法 |
| --- | --- |
| 主键和整型 | `BIGINT`、`INT`、`SMALLINT`。达梦都支持，不需要改成 `NUMBER` |
| 大文本 | `CLOB` |
| 时间戳 | `TIMESTAMP` |
| `now()` | `SYSDATE` |
| 保留字做列名 | 自有业务表严禁使用保留字列名（统一改名，由 `SqlReservedWordGuardTest` 守卫）；仅第三方 Warm-Flow 的 `flow_user."TYPE"` 保留大写双引号，与 MyBatis-Flex `DmDialect` 一致 |

下面几种 PostgreSQL 写法在这里已经改写或者跳过：

- `ON CONFLICT`
- 带 `WHERE` 的部分索引
- `VALUES (...) AS v()`
- `DO $$`

### 唯一索引

PostgreSQL 里 `WHERE is_deleted = 0` 的部分唯一索引，在这里写成函数唯一索引，见基线里原 V7 那一段。每个键列都要包一层：

```sql
CASE WHEN is_deleted = 0 THEN 列 END
```

达梦按 Oracle 的规则判断唯一：整组键全是 NULL 的行互不冲突，只有一部分列是 NULL 时仍然会冲突。所以不能只包一列。

也不要写成 `(列, is_deleted)`。那样同一个键删除两次就会冲突。

### DDL 不会回滚

达梦的 DDL 是自动提交的，迁移失败时不会回滚。

发布之后新增的脚本里，需要中止迁移的检查要放在这个脚本的所有 DDL 之前。基线里原 V7 那一段对重复手机号的检查就是这样写的。

迁移失败后，`flyway_schema_history` 里会留下一条 `success = 0` 的记录。

处理完问题后，要先删掉这条记录或者执行 `flyway repair`，再重新运行。
