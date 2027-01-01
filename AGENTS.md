# AGENTS.md — mugsun-boot

本文件写给在本仓工作的开发者和 AI 助手。内容以本仓代码为准；已下沉为自动化守卫（`*GuardTest` / Maven Enforcer）的铁律不再重复写成冗长散文。

## 仓库是什么

后端参考实现，依赖 [mugsun-core](https://github.com/mugsun/mugsun-core)（`1.1.0`，Spring Boot 4 + Jackson 3 `tools.jackson`，托管 `jqwik` 与 `mugsun-starter-datasource`）。Maven 多模块：

| 模块 | 作用 |
| --- | --- |
| `mugsun-boot-core` | 系统业务（用户、租户、权限、验证码、工作流、TOTP MFA 等） |
| `mugsun-boot-gis` | GIS 可选模块 |
| `mugsun-boot-track` | 埋点服务端可选模块 |
| `mugsun-boot-ai` | AI 可选模块（含鉴权双向 `/api/mcp` 与 `/v1/**`） |
| `mugsun-boot-server` | 可运行应用入口与集成测试 |

## 分层与命名

包根：`com.mugsun.boot.<业务包>`。业务子包：`entity`（继承 `BaseEntity`，不含 `tenantId`，需要隔离的表自行声明）、`mapper`（继承 `BaseMapper`）、`service`（具体类，**无** `Service`/`ServiceImpl` 成对接口）、`controller`（`@RequestMapping` + `@SaCheckPermission` + 返回 `R`）。写前调用 `sanitizeForInsert()` / `sanitizeForUpdate()`。

## 租户与数据权限

- **租户（`com.mugsun.boot.tenant`）**：`TenantContext`（`current`/`execute`/`ignore` 唯一忽略入口）、`MugsunTenantContextBridge`（桥接 `mugsun-core` `TenantContextHolder` 供 `OutboxTemplate`/`OutboxRelay` 与 `mugsun-starter-datasource` 使用）、`ReadReplicaSpiConfiguration`（读写分离 `TenantDataSourceResolver` / `WriteStickyActorResolver` 业务适配）、`TenantTaskDecorator`、`TenantGuardInterceptor`（fail-closed：空会话租户拒绝、平台专属/写保护、套餐强制）、`TenantValidator`（`validate` + `validateForPath` 供 `/system/**`、`/api/mcp`、`/v1/**` 统一执行）。平台超管 = 平台租户 `000000` **且**持内置 `admin` 角色。
- **数据权限（`com.mugsun.boot.datascope`）**：查询加 `@DataScope` + `DataScopeTables.register`；写接口不自动注入，须自行校验（用户管理用 `UserDataScopeGuard`）。与租户隔离正交。

## Flyway 单基线迁移

主库六套方言同义单基线 **`V1__baseline.sql`**（`migration/` PG/金仓、`migration-dm/` 达梦、`migration-og/` openGauss、`migration-mysql/` MySQL 8、`migration-oracle/` Oracle 23、`migration-sqlserver/` SQL Server 2022），埋点库单基线 **`T1__baseline.sql`**（`db/track/migration/` 与 `migration-mysql/`）；保留非事务 `CONCURRENTLY` Java 迁移（`V17`、`T4`）与 `-- section: <名称>` 段头。删改脚本后先 `mvn clean` 防 `target/` 残留。

## 自动化守卫（代码即记忆）

下列红线全部由 CI 自动化阻断（不再靠人工背诵）：
- **迁移与方言**：`SingleBaselineMigrationGuardTest`、`SqlReservedWordGuardTest`（仅允许 `flow_user.type`/`undo_log.context`）、`ColumnCapacityGuardTest`（Argon2id/SM4-GCM `<=255` + 六方言建表列宽）、`HighVolumeIndexGuardTest`、`ProtectedTableGuardTest`、`OpenGaussMigrationBanTest`、`scripts/check-released-migrations.sh`。
- **认证、模块与依赖**：`AuthAndModuleGateCompletenessGuardTest`（全控制器认证/模块闸门/套餐闭环）、`TenantSurfaceGuardTest`、`SpiContractGuardTest`、`SpringAiSurfaceGuardTest`、`SpringComponentConstructorGuardTest`、`ProdJacksonTestGuardTest`（安全/认证/租户单测须用 `TestJson.prodJsonMapper()`）、`scripts/check-banned-dependencies.sh`（Spring AI / MCP 与 Jackson 3 单管道守卫）、`*I18nBundleTest`。
- **属性与变异门禁**：`CryptoAndAuthPropertyTest`、`SecurityAndIsolationPropertyTest`（`jqwik`）；`-Pmutation` PITest 100% 变异与测试强度（含 `TotpService` 等 12 个高危核心类）。

## 组件速查

| 需求 | 位置 |
| --- | --- |
| 统一返回 / 异常 | `R` / `ServiceException` / `ForbiddenException` |
| 分布式锁 | `@DistributedLock` / `LockTemplate`（锁名不带 `mugsun:` 前缀） |
| 多语言 | 提示语写中文，英文配 `src/main/resources/i18n/mugsun-boot*_en.properties`；带参用 `I18n.get`、`Sentences.join`、`StoredSentence`；过滤器写 JSON 用 `DirectResponse.msg` |
| 调大模型 | 注入 `ChatClient.Builder`（`mugsun-boot-ai`），用法见 `docs/Spring-AI接入.md` |
| 本地密钥示例 / 可选装配 | `config/application-local.yml.example` / `docs/可选模块装配.md` |

## AI 一键启停与联调指南

在本仓根目录运行 `scripts/ai-stack-status.sh --json --timeout 1`，省略 `--json`
看摘要。脚本只读，查询成功退出 0。看 `ready` 判断服务就绪，工具和仓库另看
`tools`、`repos`。用 `--offline-check --mock-up postgres,redis` 可无网络模拟仅依赖就绪。

1. 准备 JDK 25+、Docker Compose v2，PC 需 Node.js 22.13+、pnpm 11.11+。
   按 `requiredEnv` 从本地密钥管理器导出变量（Bash 也可用 `read -rs` 静默输入后导出）。
   Compose 必须有 `MUGSUN_POSTGRES_SUPER_PASSWORD`、`MUGSUN_DB_PASSWORD` 和
   `MUGSUN_REDIS_PASSWORD`。已有卷沿用原口令，后两项与 Boot 共用。
2. 依次执行 `nextCommands`。默认用 `docker compose up -d --wait` 启动依赖，
   用 `./mvnw` 打包并以 `dev` 启动 Boot，另开终端从本仓执行 PC 命令。
   只读演示用 `prod,demo`，按 `deploy/demo/README.md` 单独部署。
3. 复查 `http://127.0.0.1:8080/actuator/health` 返回 HTTP 200 且状态为 `UP`。
   已监听但未就绪时先查 `/ping` 和启动日志，勿重复启动。PostgreSQL 5432、
   Redis 6379、PC 3006 只测 TCP。改端口须向探针导出 `MUGSUN_DB_PORT`、
   `MUGSUN_REDIS_PORT`、`SERVER_PORT` 或 `VITE_PORT`。
4. 停止时在 PC、Boot 终端依次按 Ctrl+C，再在原环境执行 `docker compose stop` 保留卷。

联调改动后跑 `ArchUnitArchitectureGuardTest` 和 `SqlAstMigrationGuardTest`。
需要工作区检查和配方时，从本仓运行 `(cd ../mugsun-skills && node mcp/mugsun-mcp-server.mjs)`
启动 mugsun-skills 的 stdio MCP，先调用 `mugsun_inspect_workspace`。

## 测试与构建

```bash
mvnd -B -T 1C -Pfast test                     # 快速并行回归（排除 slow / integration）
mvnd -B install -DskipTests                   # 仓库根带 -am 构建，防吃到 ~/.m2 旧 jar
mvnd -B verify                                # 全量含 Testcontainers 集成测试
mvnd -B -pl mugsun-boot-core -Pmutation test-compile org.pitest:pitest-maven:mutationCoverage
mvnd -B spotbugs:check                        # FindSecBugs 安全基线检查
scripts/check-released-migrations.sh && scripts/check-banned-dependencies.sh
```

- `java -jar` 启动须显式传 `--spring.profiles.active=...`。
- 集成测试自起 Testcontainers，不连共享本地库。`.gitleaks.toml` allowlist 改动须经安全审查。

## 提交与推送

- Conventional Commits（中文主题 `<= 50` 字、无 emoji），`CHANGELOG.md` 每行 `<= 80` 字；不用 `git stash`。
- 默认仅本地提交，推送前须核对对应提交的必需检查全绿，禁止 force push。
