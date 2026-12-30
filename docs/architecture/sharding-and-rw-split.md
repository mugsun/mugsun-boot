# 读写分离与水平分库分表架构指南

本文说明 `mugsun-boot` 基于 `mugsun-starter-datasource`（`com.mugsun.core.datasource.*`）与 MyBatis-Flex `FlexDataSource` 的声明式读写分离机制（`@ReadOnly` + `ReadOnlyReplicaAspect`），说明它与多租户数据源路由（`@TenantRouted`）及事务边界的协同规则，并给出面向亿级数据的分库分表演进路线。

## 1. 为什么采用「渐进式扩展」而非一步分片

单库加索引与合理分页足以支撑大多数企业级 SaaS 系统的前千万行规模。过早引入分布式分片中间件会带来跨分片 JOIN 受限、全局事务开销、运维排障复杂等问题。`mugsun-boot` 推荐按容量阶段渐进演进：

| 阶段 | 数据量级 / 瓶颈特征 | 推荐方案 | 对应能力 |
| --- | --- | --- | --- |
| **L1 单库极致优化** | 单表 < 1,000 万行 | 覆盖索引 + 短 TTL 计数缓存 + 延迟关联深分页 + Keyset 游标导出 | `V1`/`V19`/`V20`、`HighVolumePageHelper`、`deploy/db-tuning/` |
| **L2 读写分离 + 原生分区** | 读多写少、报表/审计/导出挤占主库 CPU；日志/埋点表按月膨胀 | `@ReadOnly` + `ReadOnlyReplicaAspect` 只读副本路由；时间序列按月声明式分区 | `FlexDataSource` 副本池、`mugsun-boot-track` 月分区 |
| **L3 租户物理分库 + 业务垂直拆库** | 大客户合规独立库/独享 IO；单体模块写热点分化 | 租户 `DATASOURCE`/`SCHEMA` 物理隔离；按业务域拆分独立库 | `@TenantRouted`、`TenantDataSourceRegistry`、多数据源垂直拆库 |
| **L4 水平分片（Sharding）** | 单租户单表 > 5,000 万–1 亿行，写吞吐逼近单机上限 | 透明代理分片（Citus / ShardingSphere-Proxy / PolarDB-X / TiDB），以 `tenant_id` 为核心分片键 | `FlexDataSource` 无侵入对接，64 位单调雪花 ID 天然无冲突 |

---

## 2. 声明式读写分离：`@ReadOnly` + `ReadOnlyReplicaAspect` + `FlexDataSource`

### 2.1 整体路由链路

MyBatis-Flex 的 `DataSourceKey` 本质是一个 **ThreadLocal 栈**（`DataSourceKey.use(key)` 压栈、`DataSourceKey.clear()` 弹栈），允许嵌套切面安全配对并在返回后自动恢复外层数据源。

```mermaid
flowchart TD
    Req["HTTP / Service 请求"] --> TenantCtx["TenantContext 绑定 tenantId"]
    TenantCtx --> TenantAspect["TenantRoutedAspect (@Order 0)<br/>解析 primary 或 tenant_<code>"]
    TenantAspect --> TxCheck{"是否处于可写 @Transactional ?<br/>(isActualTransactionActive && !readOnly)"}
    TxCheck -- 是 --> StayPrimary["强制留在主库/当前事务源<br/>杜绝写事务中途切副本"]
    TxCheck -- 否 --> RoAspect["ReadOnlyReplicaAspect (@ReadOnly)"]
    RoAspect --> IsolationCheck{"当前路由键是否为租户独立源?<br/>(tenant_<code>)"}
    IsolationCheck -- "独立库 / Schema 租户" --> TenantReplica{"是否注册了该租户专用副本?<br/>(tenant_<code>_replica*)"}
    TenantReplica -- 是 --> UseTenantReplica["DataSourceKey.use(tenant_<code>_replica)"]
    TenantReplica -- 否 --> KeepTenantPrimary["保持 tenant_<code> 主源<br/>严禁跨租户路由到共享主库副本"]
    IsolationCheck -- "共享主库 (FIELD 策略 / primary)" --> HasReplica{"FlexDataSource 是否存在可用只读副本?"}
    HasReplica -- 是 --> SelectReplica["按策略选中副本 (如 replica / replica-1..N)<br/>DataSourceKey.use(replicaKey)"]
    HasReplica -- 否 --> FallbackPrimary["无副本或副本异常 -> 透明回落 primary"]
    UseTenantReplica --> FlexDS["FlexDataSource 获取连接"]
    KeepTenantPrimary --> FlexDS
    SelectReplica --> FlexDS
    FallbackPrimary --> FlexDS
    StayPrimary --> FlexDS
```

### 2.2 数据源配置示例

在 `application.yml`（或生产覆写配置）中为 `mybatis-flex.datasource` 注册一个或多个只读副本数据源，保持 `default-datasource-key: primary`：

```yaml
mybatis-flex:
  default-datasource-key: primary
  datasource:
    primary:
      type: hikari
      url: ${MUGSUN_DB_URL}
      username: ${MUGSUN_DB_USERNAME}
      password: ${MUGSUN_DB_PASSWORD}
      maximum-pool-size: 20
      minimum-idle: 5
    replica-1:
      type: hikari
      url: ${MUGSUN_DB_REPLICA_1_URL}
      username: ${MUGSUN_DB_REPLICA_USERNAME:${MUGSUN_DB_USERNAME}}
      password: ${MUGSUN_DB_REPLICA_PASSWORD:${MUGSUN_DB_PASSWORD}}
      maximum-pool-size: 20
      minimum-idle: 5
      read-only: true
    replica-2:
      type: hikari
      url: ${MUGSUN_DB_REPLICA_2_URL}
      username: ${MUGSUN_DB_REPLICA_USERNAME:${MUGSUN_DB_USERNAME}}
      password: ${MUGSUN_DB_REPLICA_PASSWORD:${MUGSUN_DB_PASSWORD}}
      maximum-pool-size: 20
      minimum-idle: 5
      read-only: true
```

> [!TIP]
> - 副本池显式设置 `read-only: true`（PostgreSQL / MySQL 驱动层开启只读会话优化并防止误写）。
> - 未配置任何副本时，`ReadOnlyReplicaAspect` 自动回落 `primary`，开发/测试与单机部署零配置即可正常运行。
> - Flyway 迁移与 `DataInitializer` 只作用于 `primary`，切勿将副本配置为默认数据源。

### 2.3 代码用法

在纯查询、报表聚合、日志分页、大批量导出等可容忍毫秒–秒级主从延迟的 Service / Controller 方法上标注 `@ReadOnly`：

```java
@Service
public class AuditQueryService {

    @ReadOnly
    public Page<SysOperLog> pageOperLogs(OperLogQuery query) {
        // 自动路由至 FlexDataSource 中的可用只读副本；无副本时回落 primary
        return highVolumePageHelper.paginate(...);
    }

    @ReadOnly(replica = "replica-analytics")
    public ReportSummary heavyReport(ReportQuery query) {
        // 指定专用分析副本，避免慢查询拖累常规在线读副本
        return reportMapper.aggregate(query);
    }
}
```

### 2.4 与 `@TenantRouted` 及 `@Transactional` 的协同约束

这是多租户场景下最容易踩坑的边界，必须严格遵守以下 4 条不变量：

1. **事务优先（防半程切源与连接泄漏）**
   - 若外层已开启可写事务（`@Transactional` 且 `readOnly = false`），Spring 事务管理器已将主库 `Connection` 绑定到当前线程。`ReadOnlyReplicaAspect` 检测到活跃可写事务时必须跳过副本切换，维持原主库数据源。
   - 若外层显式声明 `@Transactional(readOnly = true)` 且切面优先级高于事务切面（`@Order` 数值更小，早于 Spring `TransactionInterceptor` 执行），则整个只读事务可稳定运行在只读副本上；注意不要在同一只读事务内穿插写操作。
2. **租户隔离优先（防跨租户串库）**
   - `TenantRoutedAspect`（`@Order(0)`）先于业务查询解析当前租户隔离策略：
     - `FIELD` 策略租户返回 `primary`：`ReadOnlyReplicaAspect` 可安全切换至共享主库的只读副本（SQL 仍由 MyBatis-Flex `TenantFactory` 自动注入 `tenant_id = ?`）。
     - `DATASOURCE`（`isolation_type = 1`）或 `SCHEMA`（`isolation_type = 2`）租户返回 `tenant_<code>`：**严禁**切到共享主库的 `replica-*`（共享主库不含该租户独立表，甚至可能存在同名空表或其它租户数据！）。仅当该租户显式配置了同名租户副本键（如 `tenant_<code>_replica*`）时才路由至其专属副本，否则必须停留在 `tenant_<code>`。
3. **写后即读一致性（Read-Your-Own-Writes, RYOW）**
   - 以下路径 **禁止** 标注 `@ReadOnly`：
     - 登录认证、密码校验与透明重哈希（Argon2id）、TOTP 二次验证、刷新令牌与在线踢人；
     - 写后立即回查详情/回显的表单提交、审批流状态机流转（`flow_*` 行锁事务）、配额原子扣减（`AiQuotaMapper`）；
     - 操作日志哈希链写入与链头加锁（`sys_oper_log_chain` `SELECT ... FOR UPDATE`）；
     - 租户/角色/权限变更后的元数据即时重载与 `SharedStateSyncTask` 版本同步。
4. **虚拟线程与异步任务透传**
   - `DataSourceKey` 与 `TenantContext` 基于 `ThreadLocal`。进入 `@Async` 虚拟线程或子线程前，通过 `TenantTaskDecorator` 透传租户上下文；子线程内的只读查询应通过独立 Spring Bean 方法调用触发 `@ReadOnly`（避免同类自调用绕过 AOP 代理）。

### 2.5 主从延迟治理与健康摘除

- **健康探活与自动降级**：副本连接池配置 `connection-timeout`（如 `3000ms`）与健康检查；副本不可达或延迟超阈值（如 PostgreSQL `pg_last_xact_replay_timestamp()` / MySQL `Seconds_Behind_Master` 超过 5 秒）时，运维/负载均衡层将其摘除，应用层自动回落其余健康副本或 `primary`。
- **只读驱动直连 vs 连接池代理**：
  - 小规模（1 主 1–2 从）：直接在 `FlexDataSource` 注册副本 HikariCP 池，简单可控、零额外网络跳数。
  - 中大规模（1 主多从、自动故障转移）：建议前端放置 **PgBouncer / HAProxy / Patroni**（PostgreSQL）或 **ProxySQL / RDS 只读地址**（MySQL），应用侧只需注册一个逻辑只读 VIP `replica`，由基础设施接管主从切换与延迟摘除。

---

## 3. 水平分库分表演进指南

### 3.1 垂直拆库（按业务域）

当单体主库出现明显的领域 IO 争抢（例如高频日志写入、AI 知识库检索、审批流引擎与核心 RBAC 争抢同一批缓冲池与 WAL 带宽）时，优先走 **垂直拆库** 而非水平分表：

- `mugsun-boot` 已将埋点分析拆为独立数据源（`mugsun-boot-track` + `TrackFlywayConfig` + 独立 `T*` 迁移），天然避免高写入埋点流量拖垮主库。
- 业务规模继续增长时，可按模块边界将日志、审计、AI、GIS 等领域表进一步垂直拆分至独立数据源，各自独立维护连接池与存储容量。

### 3.2 租户级物理分库（无需分片中间件）

对多租户 SaaS 而言，**按租户分库是最经济、隔离度最高的水平扩展手段**：

1. 普通中小租户共享 `primary`（`FIELD` 模式，`tenant_id` 行级隔离）。
2. 超大租户或有合规专库要求的政企租户，在 `sys_tenant_datasource` 登记独立库（`isolation_type = 1`）或独立 Schema（`isolation_type = 2`），经 `TenantDataSourceRegistry` 运行期动态探活并挂载进 `FlexDataSource`。
3. 业务代码仅需标注 `@TenantRouted`，无需关心物理库数量增减。

### 3.3 大表分区与水平分片设计

当单库内的**单张热点表**突破 5,000 万行或磁盘体积超百 GB 时，按以下原则实施分区或分片：

1. **优先原生时间分区（日志 / 审计 / 埋点 / 通知记录）**
   - 适用表：`sys_oper_log`、`sys_login_log`、`sys_api_log`、`sys_error_log`、`sys_usual_log`、`sys_data_audit`、`sys_notify_record`、`track_event`。
   - PostgreSQL 使用 `PARTITION BY RANGE (create_time)` 按月分区（参考 `mugsun-boot-track` 的 `track_event_YYYY_MM`），历史归档直接 `DROP TABLE` / `DETACH PARTITION`，彻底消除 `DELETE` 产生的 VACUUM 膨胀与长锁。
   - 查询条件强制携带时间范围以命中分区裁剪（Partition Pruning），配合 `V19`/`V20` 复合索引。
2. **分片键选择（SaaS 业务大表）**
   - **首选 `tenant_id` 作为主分片键**（复合分片键 `(tenant_id, create_time)`）：
     - 平台所有租户表查询均自动携带 `tenant_id = ?`（MyBatis-Flex `TenantFactory`），确保 99% 在线请求精准路由到 **单一分片**，避免全分片广播（Scatter-Gather）放大尾部延迟。
     - 单租户内的联表查询、局部事务和唯一索引（如 `(tenant_id, post_code)`、`(tenant_id, username)`）天然落在同一分片内，无需跨片分布式事务。
   - **主键生成**：平台统一使用 64 位单调雪花 ID（`mugsun-core` / `MachineNumberIdGenerators` 10-bit workerId），不依赖数据库自增序列，跨分片天然全局唯一且局部有序，对 B+ 树写入友好。
3. **透明分片引擎选型建议**

| 主库引擎 | 推荐水平扩展方案 | 接入方式 | 适用场景 |
| --- | --- | --- | --- |
| **PostgreSQL** | Citus / Neon / 阿里云 PolarDB-PG 分布式版 | 标准 PG JDBC 协议直连，按 `tenant_id` 建分布表 | 保持 PostGIS / pgvector / PG 生态完整能力 |
| **MySQL 8** | ShardingSphere-Proxy / Vitess / PolarDB-X / TiDB | 标准 MySQL 协议代理，应用层零代码改造 | 存量 MySQL 团队、大并发在线交易 |
| **Oracle / 达梦 / SQL Server** | 表分区（Range/Hash Partitioning）+ 租户物理分库 | `TenantDataSourceRegistry` + 原生分区表 | 政企信创及传统商业库大表治理 |

### 3.4 分片后的运维与一致性红线

- **严禁把平台元数据小表分片**：`sys_tenant`、`sys_menu`、`sys_dict`、`sys_param`、`sys_role` 等低频写、高频读表应作为广播表或固定留在 `primary` 主库，并依托 JetCache 两级缓存卸载读压。
- **操作日志哈希链（`sys_oper_log_chain`）**：若对 `sys_oper_log` 按租户拆库，须将链头锁行改为「每库独立链头」或按租户编号分链，避免跨库分布式锁成为全局写瓶颈。
- **在线 DDL 与迁移治理**：分片库升级遵循「先加可空列 → 双写回填 → 切读 → 下线旧列」的 Expand-Contract 模式；Flyway 仅对单库或模板库执行，多物理分片通过编排工具按批次灰度执行并校验 `flyway_schema_history`。
- **禁止跨分片深分页**：即使分片后，深分页 `OFFSET` 仍会在汇聚层放大内存消耗；全仓继续强制执行 `PageBounds` 上限与导出接口的 Keyset Seek（`id < lastId`）游标扫描。
