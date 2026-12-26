# 主库的迁移脚本

这个目录是主库的 Flyway 迁移脚本，用 PostgreSQL 语法编写。PostgreSQL 和人大金仓都用这一套。

金仓的部署步骤见[信创国产库适配指南](../../../../../../docs/信创国产库适配指南.md)。

## 目录里有什么

| 迁移 | 内容 |
| --- | --- |
| `V1__baseline.sql` | 统一单基线。全新安装只执行这一个 SQL 文件 |
| `V17__gis_feature_wrap_index` | Java 迁移，在 `db.migration` 包里。建部分 GiST 索引 `idx_gis_feature_wrap`。没有 PostGIS 时跳过 |

PostgreSQL 上全新的库迁移完，`flyway_schema_history` 里只有这两条记录。

各逻辑段前以 `-- section: <名称>` 标出所属领域，见[基线里的各段](#基线里的各段)。

V17 用 `CREATE INDEX CONCURRENTLY` 建索引。这条语句不能在事务里执行，所以它是单独的 Java 迁移，没有并进基线。

## 规则

### 发布前（本地重构 / 开发）

- 改库直接改基线，目录里不留增量脚本。
- 六套方言基线要同步修改，保持同义。
- 改完要重建库。

改已有的表或数据，直接改基线里对应的语句。

新增的内容可以先写成增量脚本，再并进基线：

1. 在本目录写 `V18__说明.sql`。
2. 转换出达梦和 openGauss 的版本，写法见下面的命令。转换结果要人工检查。
3. 运行合并脚本。它把三个文件各自接到基线的末尾，加上段头，再删掉这三个文件。

```bash
DB=mugsun-boot-core/src/main/resources/db

python3 scripts/pg_to_dm.py
python3 scripts/pg_to_opengauss.py $DB/migration/V18__说明.sql $DB/migration-og/V18__说明.sql

python3 scripts/squash_flyway_baseline.py --dry-run   # 只列出会合并哪些文件
python3 scripts/squash_flyway_baseline.py             # 合并为 V1__baseline.sql / T1__baseline.sql
```

#### 为什么要重建库

Flyway 会比对已执行脚本的校验和。基线改过以后，旧库启动时校验失败，应用不会启动。

重建的做法：

- 用 `docker compose` 起的库：`docker compose down -v` 删掉数据卷，再 `docker compose up -d`。
- 自己装的 PostgreSQL：删掉 `mugsun` 和 `mugsun_track` 两个库，再执行 `scripts/init-db.sql` 建空库。

Redis 里的缓存也一起清掉。然后启动应用，Flyway 会从零迁移。

#### 删掉或改名脚本以后要清 target

Maven 不会删掉 `target/classes` 里已经没有源文件的资源。

迁移脚本删掉或改名以后，旧的那一份还留在 `target` 里，启动时 Flyway 报错：

```text
Found more than one migration with version 1
```

先执行一次 `mvn clean`，再编译。拉取到合并基线的这次改动以后，也要这样做一次。

### 1.0.0 发布之后

- 已发布的迁移不能修改，一个字节都不行。
- 每次改库都新增一个 `Vn__说明.sql`。
- 六套方言脚本要一起新增，版本号相同，含义相同。
- 脚本尽量写成幂等的。

### 发布清单

已发布的迁移记在仓库根目录的 `db/RELEASED-0.2.sha256` 里。

CI 的 `Guard released migrations` 步骤会比对哈希，登记过的文件被改过就失败。

发布 1.0.0 时把主库六套方言和埋点库两套方言基线登记进去；之后每次发版，把这一版新增的迁移追加进去。

清单只能追加。清单里的行用脚本生成：

```bash
scripts/check-released-migrations.sh --print <文件...> >> db/RELEASED-0.2.sha256
```

## 版本号怎么取

新脚本的版本号取合入时 `main` 上最大的号加 1。Java 迁移也占版本号。

现在最大的号是 V17，所以基线之后的第一个新脚本是 `V18__说明.sql`，不是 `V2`。

库里已经执行过更高的版本时，再遇到低版本的新脚本，Flyway 的默认校验会拒绝启动。

版本号只增不补。中间跳号是正常的，不要回填空号。

## 已有的库要重建

用旧版多脚本建的库不能直接与单基线对齐迁移历史。启动时 Flyway 校验失败，应用不会启动，日志里有这样的内容：

```text
Migration checksum mismatch for migration version 1
Detected applied migration not resolved locally: 2.
```

开发库直接重建。

这次合并没有提供保留数据的升级办法。库里有要保留的数据时，要自己导出，重建以后再导入。

只读演示环境也要重建。它启动时由 `DemoSchemaGuard` 做同样的校验。

## 其他数据库的脚本

| 数据库 | 目录 | 基线 |
| --- | --- | --- |
| 达梦 | [`../migration-dm/`](../migration-dm/README.md) | `V1__baseline.sql` |
| openGauss-lite 5.1 / 6.0 | [`../migration-og/`](../migration-og/README.md) | `V1__baseline.sql` |
| MySQL 8.0 / 8.4 | [`../migration-mysql/`](../migration-mysql/README.md) | `V1__baseline.sql` |
| Oracle 23c / 19c+ | [`../migration-oracle/`](../migration-oracle/README.md) | `V1__baseline.sql` |
| SQL Server 2022 | [`../migration-sqlserver/`](../migration-sqlserver/README.md) | `V1__baseline.sql` |
| 埋点库（PG） | `mugsun-boot-track/src/main/resources/db/track/migration/` | `T1__baseline.sql` |
| 埋点库（MySQL 8） | `mugsun-boot-track/src/main/resources/db/track/migration-mysql/` | `T1__baseline.sql` |

达梦、openGauss 和 MySQL 8 的脚本最初由 `scripts/pg_to_dm.py`、`scripts/pg_to_opengauss.py` 和 `scripts/pg_to_mysql.py` 从本目录转换而来。

这两个转换器都不会改动已有的基线。PostgreSQL 的基线改了以后，另外两份基线要手工同步。

openGauss 不能用 Flyway，只能用 gsql 手工执行脚本，库也要建成 `DBCOMPATIBILITY 'PG'`。

原因和步骤见那个目录的说明。

埋点库用的是另一个数据源，脚本单独编号，版本号以 `T` 开头。它的说明在那个目录的 `README.md` 里。

## 基线里的各段

| 逻辑段（`-- section:`） | 内容 |
| --- | --- |
| `core-schema` | 核心表结构与初始种子（RBAC、租户、工作流、AI、GIS、埋点权限及 `1.0.0` 更新日志） |
| `file-permissions` | 附件的归属列 `sys_attach.create_user`，以及 `sys:file:manage`、`sys:file:public`、`sys:file:remove` 三个权限 |
| `unique-index-delete-flag` | 唯一索引只约束未删除的行。PostgreSQL 在 `core-schema` 中已是部分唯一索引，此段用于与其他方言对齐 |
| `oper-log-chain-guard` | 操作日志哈希链的链头锁表 `sys_oper_log_chain`，以及 `chain_prev` 的唯一索引 |
| `tenant-captcha` | 租户的验证码开关 |
| `tenant-captcha-types` | 租户可以用的验证码题型 |
| `tenant-code-full-unique` | `uk_tenant_code` 保持全量唯一（含已删除行），租户编号不可复用；`uk_tenant_ds_code` 仅约束未删除行 |
| `export-import-upload-flow-perm` | 用户导出、导入、附件上传、表单和流程的细粒度按钮权限码 |
| `register-role-upload` | 内置「普通用户」角色、参数 `security.register.register-role-code` 与上传权限 |
| `user-must-change-password` | `sys_user.must_change_password` 列，标记首次登录必须改密码 |
| `gis-feature-wraps-antimeridian` | `gis_feature.wraps_antimeridian` 生成列，标记要素是否跨 180° 经线。没有 PostGIS 时跳过 |
| `track-error-issue-perm` | 错误问题单的写权限 `sys:track-error-issue:edit`，读权限沿用 `sys:track-error:list` |
| `track-ask-perm` | 「问数据」菜单和它的权限 `sys:track-ask:list` |
| `track-spatial-perm` | 空间行为分析的读权限 `sys:track-spatial:list` |
| `form-tenant` | 低代码表单的 `sys_form` 和 `sys_form_data` 租户列与租户内唯一索引 `uk_form_tenant_key` |
| `track-storage-quota-params` | 埋点回放和响应体的三个存储容量参数 |
| `track-journey-perm` | 「访问路径」菜单和它的权限 `sys:track-journey:list` |
| `rate-limit-and-holiday` | 限流规则与节假日管理表与菜单权限 |
| `sys-post-unique-index` | `sys_post (tenant_id, post_code)` 租户内软删除感知唯一索引 |
| `log-time-and-operator-indexes` | `sys_oper_log` / `sys_login_log` 时间区间与操作人复合索引 |
| `benchmark-composite-indexes` | 千万级压测 8 组复合索引 |
| `security-and-oss-enhancements` | `sys_user` 盲索引列与查询索引、`sys_user_mfa` 表、`sys_oss` 扩展列及 5 个口令/密文列宽 255 |

V17 不在基线里，它是上面说的 Java 迁移，在基线之后执行。

测试按段头读取各段的内容（`MigrationBaseline.section`），所以 `-- section: <名称>` 段头不要删，也不要改名。

### 几段的补充说明

V17 不在事务里执行，所以主库的 Flyway 要用会话级的锁。这项配置在 `FlywayPgCompatConfig` 里。

`track-storage-quota-params` 的三个参数是：

- `track.storage.daily-max-bytes`
- `track.storage.app-daily-max-bytes`
- `track.storage.min-free-bytes`
