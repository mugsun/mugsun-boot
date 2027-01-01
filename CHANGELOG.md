# Changelog

本文件记录 `mugsun-boot` 的重要变更，格式遵循 Keep a Changelog 与语义化版本。

## [Unreleased]

## [2.0.0] - 2027-01-01

### 破坏性变更
- 最低编译与运行要求全面升级至 JDK 25 LTS，接入 Maven Central `mugsun-core`
  `2.0.0` 并统一 Dockerfile（Temurin 25 多架构钉 SHA-256）与 AST 守卫基线。

### 新增
- `scripts/ai-stack-status.sh` 只读检查本地工具、同级仓库、端口与 Boot 健康状态，
  按缺失服务给出启动命令，支持 JSON 输出和离线模拟。联调与停止步骤见 AGENTS.md。
- `ArchUnitArchitectureGuardTest` 用 ArchUnit 1.4.2 检查分层依赖、Bean 构造器、
  事务内远程 I/O、实体继承及端点鉴权和返回类型，并检查存量例外是否失效。
- `SqlAstMigrationGuardTest` 用 JSqlParser 5.2 检查主库和埋点库迁移中的
  凭证列宽、Oracle 空串默认值和逻辑删除唯一索引，DDL 解析失败时报告文件及行号。
- 新增六方言 V20 迁移（`gis_layer.source_digest` 与 `feature_digest`）及
  埋点库 T6 迁移（`track_replay_block` 分片预留表、`cleaning` 冻结标记与
  `legacy_last_seq`），支撑 GIS O(1) 副本就绪校验与回放多段 Claim-Check。
- 新增 `TrackWriteDialectGuard` 启动方言守卫（覆盖 `TrackEventConsumer` 与
  `TrackReplayConsumer`），阻止非 PG 埋点库静默启动。
- 短信发送接口 `POST /app/auth/sms-code` 与 `/auth/sms-code` 支持
  `purpose=login|cancel`，注销码独立存 Redis 键并强制校验本人绑定手机。
- 新增 3 项永久架构守卫：`SqlServerForUpdateGuardTest`（禁六方言模块裸调
  `.forUpdate()`）、`ServiceExceptionI18nGuardTest`（反向中文异常翻译覆盖）
  与 `NoStorageIoInTransactionGuardTest`（禁事务内直调对象存储 I/O）。

### 变更
- `SqlReservedWordGuardTest` 和 `ColumnCapacityGuardTest` 改用 JSqlParser 5.2
  的 SQL AST 检查表名、列名、字段类型与约束。
- `docker-compose.demo.yml` 向 `pc` 容器透传 `MUGSUN_DEMO_MODE`、
  `MUGSUN_DEMO_USERNAME` 与 `MUGSUN_DEMO_PASSWORD` 运行时演示配置。
- GIS 矢量瓦片端点支持 `ETag`、`If-None-Match` 304 零渲染短路与 `?v=`
  版本化私有缓存（`private, max-age=3600`），热路径零 `data_json` TOAST 读取
  与零 `COUNT(*)`。
- 埋点批量接口 `POST /track/collect` 对齐 OTLP `PartialSuccess`：正常批返回
  `{accepted, received, rejected}`，超 `batchMax` 整批拒绝 413，队满返回 503。
- `SingleBaselineMigrationGuardTest` 原生识别 `pom.xml` 模块裁剪，无需外部
  脚手架改写测试源码；`check-released-migrations.sh` 支持 `# release-tag:` 声明。

### 修复
- 修复达梦和 openGauss 转换部分唯一索引时丢失唯一约束或阻止软删后复用键的问题，
  并补齐 Oracle 迁移守卫对 NOT NULL 后空串默认值的检查。
- 补齐 `TenantPackageModules.gatedMenuRouteNames` 边界测试，恢复 PITest 100% 变异覆盖。
- 消除全 5 模块 SpotBugs 告警：`GisFeatureStore` 与 `TrackReplayStore` 摘要比对
  改用常量时间 `MessageDigest.isEqual`，`NoticeReadService#bumpViews` 走
  `RuntimeSql` 参数化模板并按精确方法级声明静态模板规则。
- 同步只读演示端点清单 `docs/demo/readonly-endpoints.md`（纳入批量审批动作接口）。
- 隔离 `TraceLogServiceTest` 的 MyBatis-Flex 方言提示，消除同 JVM 跨测试 PostgreSQL
  方言污染导致的 H2 语法错误。
- 回放存储改用三段式 Claim-Check（短事务预留不可变 UUID 键 → 事务外无锁上传 →
  短事务行锁核验提交）并钳制 `duration_ms` 防 int32 溢出，清理改三段式并支持
  `SKIP LOCKED` 回收孤儿预留。
- 消除 `HolidayService`、`AiDatasetBizService` 与 `DbSerialNumberGenerator`
  裸 `.forUpdate()`，统一改用六方言感知 `RuntimeSql.lockRow()`；补全站内信、
  AI 配置、头像上传、通知阅读（非 PG 去全员行锁热点）与链路追踪过滤器的事务与
  并发缺陷，并补齐 32 条缺失英文异常翻译与 H2 事务测试夹具隔离。

## [1.1.0] - 2026-12-30

### 新增
- 新增六方言 V19 按租户分链审计迁移（`sys_oper_log_tenant_chain` +
  `idx_oper_log_tenant_chain_id`），消灭全局单行锁热点并支持按租户独立验链。
- 新增 PostgreSQL 原生日志按月分区运维引擎（`LogPartitionManager` 与
  `LogPartitionMaintenanceJob`）及标准 DBA 脚本
  `scripts/pg-enable-log-partitions.sql`，自动预建未来 3 个月并毫秒级回收过期分区。
- 新增 `DomainModuleBoundaryGuardTest`（JDK AST 扫描），强制守卫核心领域零环依赖、
  基础设施零反向耦合高层业务及禁止内联 FQN 偷渡跨域 Mapper，同步解耦多处越界依赖。
- 新增六方言 V18 性能索引迁移与埋点 T5 索引迁移，回收冗余索引并消除全表扫描。
- 新增读写分离健康探活摘除（`ReadReplicaHealthTracker`）与写后粘性主库窗口。
- 认证信息与工作台概览接口补充当前租户上下文（`tenantId`/`tenantName`/
  `tenantViewAll` 及 `currentTenantId`/`currentTenantName`）。
- 工作台概览接口 `GET /api/system/workbench/overview` 补充近 7 日活跃趋势
  （`charts.activity7d`）、今日登录/操作计数、部门人员分布 Top 8
  （`charts.deptUser`）、上次成功登录（`myLastLogin`）与个人最近操作
  （`myRecentOps`），同步补齐 `SqlDialect.formatDate` 与六方言 SQL 兼容。
- 新增 `.github/workflows/publish-image.yml` 多架构（`amd64`/`arm64`）
  GHCR 镜像发布与 Sigstore OIDC 溯源证明工作流。
- 新增零外部依赖 CLI 工具 `scripts/customize.py` 及单测
  `scripts/test_customize.py`（接入 CI），支持一键重写包名与坐标、
  按需裁剪 `gis`/`track`/`ai` 与数据库方言并保留 `mugsun-bom:1.0.0`。
- 新增 `deploy/demo/` 只读演示站一键部署套件（Caddy 自动 HTTPS、
  零编译 GHCR 镜像编排、双层只读防护与 `reset-demo.sh` 定时重置）。
- 扩充 `captcha/` 内置验证码素材：`bg/` 增至 24 张、`rotate/` 增至 28 张
  （含 12 张 16:9 满幅旋转场景）、`icons/` 增至 60 个（同步补齐 `name_en`）。

### 变更
- 升级 `mugsun-core` 依赖至 `1.1.0` 并引入 `mugsun-starter-datasource`，
  移除本地重复读写分离实现，改以薄 SPI 适配器接入租户上下文、Sa-Token、
  Redis 与 Micrometer（全仓 38 处 `@ReadOnly` 切至 `com.mugsun.core.datasource`）。
- 升级 Spring Boot 4.1.4 安全基线（Tomcat/BouncyCastle/Tika/Spring AI）。
- `Dockerfile` 构建阶段启用 `--platform=$BUILDPLATFORM`、补齐 MIT OCI 标签并
  对齐非 root `uid/gid 10001`；同步 README 预构建镜像用法与生态版本。
- `docker-compose.full.yml` 指向最新 `mugsun-pc` 提交并默认支持拉取 GHCR
  预构建镜像（`mugsun-boot:1.0.0` / `mugsun-pc:1.0.0`）。

### 修复
- 修复 `ReadReplicaSpiConfiguration` 只读副本 Micrometer 指标弱引用被 GC 回收
  退化为 `NaN` 问题，并校准 `OperLogChainGuardTest` 按租户分链唯一性断言。
- 修复 `@ReadOnly` 嵌套 `forcePrimary` 键恢复、写事务误落从库及故障重试主库。
- 修复 Warm-Flow 待办 `del_flag` 空值漏查与超管切入子租户数据权限为空问题。
- 修复 WebSocket 握手未校验停用或已删租户生命周期的问题，拒连返回 403。
- `SysUser.password` 增加 `@JsonProperty(access = WRITE_ONLY)` 防止序列化泄漏，
  补齐 `SysUserPasswordJsonTest` 单测（使用生产同构 Jackson 3）。
- `FlowService.opName(null)` 显式返回 `null`，避免 `taskOperation`
  传入空操作类型时抛出 `NullPointerException`（改为 `ServiceException`），
  补齐 `FlowServiceTaskOperationTest` 单测。

### 优化
- 升级 `Dockerfile` 与 `docker/full/boot.Dockerfile` 为 `jarmode=tools` 分层展开
  叠加 JDK 21 离线 AppCDS 归档，冷启动耗时减半且保留非 root 与 `JAVA_OPTS` 透传。
- 收缩 6 处全局切面扫描范围并优化连接池与启动项，显著缩短冷启动耗时。
- 日志清理改造为 2,000 行短事务分批删，列表接口剥离大字段并收敛 N+1 查询。
- 收敛后端异常与校验文案（屏蔽 JSON/LiteFlow/IO/上游原始泄漏，补齐密码缺失类别，
  规范短信/回调/会话标识提示与中英文国际化），`ParamService` 改为抛出业务异常。
- 原分辨率高清重编码 `captcha/` 验证码素材（`bg` 12 张 + `rotate` 16 张
  MozJPEG 渐进式编码、`icons` 44 张无损重压），总计瘦身 253.7 KiB。

## [1.0.0] - 2026-12-26

### 新增
- Spring Boot 4 + JDK 21 + Jackson 3（`tools.jackson`）单体后端参考实现，
  依赖 `mugsun-core 1.0.0`。
- 核心模块（`mugsun-boot-core`）：RBAC、多租户（行级 / 独立库 / Schema）、
  数据权限、行为验证码、TOTP MFA、国密 SM2/SM4-GCM 与盲索引、工作流、
  代码生成、低代码表单、开放平台（OAuth2 / API Key）、消息与附件、
  审计日志哈希链、读写分离（`@ReadOnly`）及等保 2.0 三级合规报告。
- 可选模块：GIS（`mugsun-boot-gis`，PostGIS / 矢量瓦片 / 空间分析）、
  埋点分析（`mugsun-boot-track`，看板 / 错误聚合 / 会话回放 / 独立月分区库）、
  AI（`mugsun-boot-ai`，模型对话 / 知识库 / 流程编排 / `/v1/**` / 鉴权 `/api/mcp`）。
- 6 套数据库方言单基线迁移（PostgreSQL / 金仓、MySQL 8、达梦 DM8、
  openGauss、Oracle 23c、SQL Server 2022）及 2 套埋点库单基线迁移。
- 云原生交付：多阶段 `Dockerfile`、`docker-compose.full.yml`、
  生产级 Helm Chart 与 CI 安全门禁（Enforcer、SpotBugs、PITest、gitleaks）。
