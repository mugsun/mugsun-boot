# 主库的迁移脚本

这个目录是主库的 Flyway 迁移脚本，用 PostgreSQL 语法编写。PostgreSQL 和人大金仓都用这一套。

金仓的部署步骤见[信创国产库适配指南](../../../../../../docs/信创国产库适配指南.md)。

## 主库迁移顺序

新库手工执行本目录的 SQL，顺序为 **V1 → V18 → V19 → V20 → V21**。
升级时先核对迁移记录，按序补齐未执行的版本。启用 Flyway 时由它执行迁移，避免重复跑脚本。
PostgreSQL 在 V1 之后、V18 之前还需检查下方的 V17 Java 迁移。

| SQL 文件 | 作用 |
| --- | --- |
| `V1__baseline.sql` | 创建基线表并写入初始数据 |
| `V18__dba_perf_indexes.sql` | 补充高频查询索引 |
| `V19__tenant_audit_chain.sql` | 按租户维护操作日志审计链 |
| `V20__gis_feature_digest.sql` | 为 `gis_layer` 增加 `source_digest` 和 `feature_digest` |
| `V21__phase4_security_ai_hardening.sql` | 增加会话版本、通知租约和 AI 请求幂等约束，调整计费精度 |

### PostgreSQL 的 V17 Java 迁移

在 V1 之后、V18 之前，PostgreSQL 装有 PostGIS 且存在 `gis_feature` 时执行
[`V17__gis_feature_wrap_index`](../../../java/db/migration/V17__gis_feature_wrap_index.java)。
没有 PostGIS 或没有该表时跳过。V17 没有对应的 SQL 文件。

手工迁移时先确认 `gis_feature.wraps_antimeridian` 存在，再按 Java 迁移的条件处理
部分 GiST 索引 `idx_gis_feature_wrap`。有效索引无需重建，失效索引需先删除再建。
`CREATE INDEX CONCURRENTLY` 和 `DROP INDEX CONCURRENTLY` 均须在事务外执行。

### 扩展与独立埋点库

- **原生空间**仅支持 PostgreSQL + PostGIS。V1 在 PostGIS 可用时创建 `gis_feature`。
  其他环境可用应用层空间查询。V20 给 `gis_layer` 加列，所有方言都要执行。
- **内置向量检索**仅支持 PostgreSQL + pgvector。请在运行 V1 前安装并启用 `vector` 扩展。
  扩展不可用时，V1 创建的 `ai_kb_vector` 没有 `embedding` 列，事后安装扩展不会自动补列。
- **人大金仓**与 PostgreSQL 共用脚本。选型时按兼容模式评估，不能据此假定支持上述两项扩展。
- **埋点写入**仅支持独立 PostgreSQL 库 `mugsun_track`。通过 `TRACK_JDBC_URL` 指定数据源，
  不复用金仓等主库。无需埋点时设置 `mugsun.track.enabled=false`。

## 迁移维护规则

- 已发布的基线和增量脚本不可修改、重命名或合并。
- 主库变更在六套方言中新增同号、同义的 `Vn__说明.sql`，尽量保证脚本幂等。
- 保留基线中的 `-- section: <名称>` 段头，见[基线里的各段](#基线里的各段)。
- 本地开发中删除或改名未发布的脚本后，先执行 `mvn clean` 再编译，避免旧资源触发重复版本错误。

### 发布清单

已发布的迁移记在仓库根目录的 `db/RELEASED-0.2.sha256` 里。

CI 的 `Guard released migrations` 步骤会比对哈希，登记过的文件被改过就失败。

清单只能追加。每次发布时用以下命令登记新增迁移。

```bash
scripts/check-released-migrations.sh --print <文件...> >> db/RELEASED-0.2.sha256
```

## 版本号怎么取

新脚本的版本号取合入时 `main` 上最大的号加 1。Java 迁移也占版本号。

当前主库最高版本是 V21。V17 是 Java 迁移，V1 后的首个 SQL 增量因此从 V18 开始。

库里已经执行过更高的版本时，再遇到低版本的新脚本，Flyway 的默认校验会拒绝启动。

版本号只增不补。中间跳号是正常的，不要回填空号。

## 从合并基线之前的旧库迁移

已经使用本套 V1 基线的库按顺序升级即可。只有早期多脚本建库的迁移历史与这套基线不兼容。
这类旧库启动时可能出现以下校验错误。

```text
Migration checksum mismatch for migration version 1
Detected applied migration not resolved locally: 2.
```

开发库直接重建。

这次合并没有提供保留数据的升级办法。库里有要保留的数据时，要自己导出，重建以后再导入。

只读演示环境也要重建。它启动时由 `DemoSchemaGuard` 做同样的校验。

## 其他数据库的脚本

| 主库 | 方言目录与执行说明 |
| --- | --- |
| 达梦 DM8 | [`../migration-dm/`](../migration-dm/README.md) |
| openGauss 5.1 / 6.0 | [`../migration-og/`](../migration-og/README.md) |
| MySQL 8.0.13+ / 8.4 | [`../migration-mysql/`](../migration-mysql/README.md) |
| Oracle 23c / 19c+ | [`../migration-oracle/`](../migration-oracle/README.md) |
| SQL Server 2022 | [`../migration-sqlserver/`](../migration-sqlserver/README.md) |

各主库目录的 SQL 版本一致，转换工具仅辅助编写新迁移。请按目标方言复核语法和扩展差异。

openGauss 必须设置 `spring.flyway.enabled=false`，按 `DBCOMPATIBILITY 'PG'` 建库，
再用 `gsql` 手工执行 [openGauss 目录](../migration-og/README.md)的脚本。

埋点迁移在 `mugsun-boot-track/src/main/resources/db/track/` 下，单独用 `T` 编号。
PostgreSQL 执行 `migration/` 中的 **T1 → T4 → T5 → T6 → T7**。
T4 是事务外执行的 Java 迁移。`migration-mysql/` 仅供结构对照。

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
