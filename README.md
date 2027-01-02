<div align="center">
  <a href="https://mugsun.com/">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="https://mugsun.com/logo-dark.svg" />
      <source media="(prefers-color-scheme: light)" srcset="https://mugsun.com/logo.svg" />
      <img src="https://mugsun.com/logo.svg" alt="Mugsun" width="220" />
    </picture>
  </a>

  <h1>mugsun-boot</h1>

  <p>基于 JDK 25 和 Spring Boot 4.1 的模块化后端，按需启用 AI、GIS 和埋点。</p>

  <p>
    <strong><a href="https://start.mugsun.com">智能选型</a> ·
    <a href="https://mugsun.com/boot/">文档中心</a></strong> ·
    <a href="#60-秒快速体验">快速开始</a> ·
    <a href="https://demo.mugsun.com">在线演示</a> ·
    <a href="./README_EN.md">English</a>
  </p>

  <p>
    <a href="https://github.com/mugsun/mugsun-boot/releases/latest"><img src="https://img.shields.io/github/v/release/mugsun/mugsun-boot?style=flat-square&color=1d84ff" alt="Release" /></a>
    <a href="https://github.com/mugsun/mugsun-boot/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/mugsun/mugsun-boot/ci.yml?branch=main&style=flat-square&label=CI" alt="CI" /></a>
    <a href="https://github.com/mugsun/mugsun-boot/actions/workflows/quality-gate.yml"><img src="https://img.shields.io/github/actions/workflow/status/mugsun/mugsun-boot/quality-gate.yml?branch=main&style=flat-square&label=Quality%20Gate" alt="Quality Gate" /></a>
    <a href="./LICENSE"><img src="https://img.shields.io/github/license/mugsun/mugsun-boot?style=flat-square&color=2ea44f" alt="License: MIT" /></a>
  </p>
</div>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://mugsun.com/screenshots/track/track-overview-dark.png" />
    <source media="(prefers-color-scheme: light)" srcset="https://mugsun.com/readme/track-overview.png" />
    <img src="https://mugsun.com/readme/track-overview.png" alt="Mugsun 管理后台数据概览" width="100%" />
  </picture>
</p>

<details>
<summary><strong>展开查看更多真实界面截图（亮暗双主题自动切换：RBAC 权限 / AI 编排 / 代码生成 / GIS 空间）</strong></summary>

<table>
  <tr>
    <td width="50%">
      <picture>
        <source media="(prefers-color-scheme: dark)" srcset="https://mugsun.com/screenshots/pc/system-menu-dark.png" />
        <source media="(prefers-color-scheme: light)" srcset="https://mugsun.com/readme/system-menu.png" />
        <img src="https://mugsun.com/readme/system-menu.png" alt="动态菜单与按钮权限管理" width="100%" />
      </picture>
      <p align="center"><sub>动态菜单与按钮级 RBAC 权限管理</sub></p>
    </td>
    <td width="50%">
      <picture>
        <source media="(prefers-color-scheme: dark)" srcset="https://mugsun.com/screenshots/pc/ai-app-orchestration-dark.png" />
        <source media="(prefers-color-scheme: light)" srcset="https://mugsun.com/screenshots/pc/ai-app-orchestration.png" />
        <img src="https://mugsun.com/screenshots/pc/ai-app-orchestration.png" alt="AI 应用编排与知识库" width="100%" />
      </picture>
      <p align="center"><sub>AI 模型网关、应用编排与 pgvector 知识库</sub></p>
    </td>
  </tr>
  <tr>
    <td width="50%">
      <picture>
        <source media="(prefers-color-scheme: dark)" srcset="https://mugsun.com/screenshots/codegen/gen-preview-dark.png" />
        <source media="(prefers-color-scheme: light)" srcset="https://mugsun.com/screenshots/codegen/gen-preview.png" />
        <img src="https://mugsun.com/screenshots/codegen/gen-preview.png" alt="可视化代码生成与源码预览" width="100%" />
      </picture>
      <p align="center"><sub>数据建模、前后端代码生成与实时预览</sub></p>
    </td>
    <td width="50%">
      <picture>
        <source media="(prefers-color-scheme: dark)" srcset="https://mugsun.com/screenshots/gis/gis-workspace-dark.png" />
        <source media="(prefers-color-scheme: light)" srcset="https://mugsun.com/screenshots/gis/gis-workspace.png" />
        <img src="https://mugsun.com/screenshots/gis/gis-workspace.png" alt="GIS 二三维空间工作台" width="100%" />
      </picture>
      <p align="center"><sub>GIS 二三维图层管理、空间查询与 MVT 矢量瓦片</sub></p>
    </td>
  </tr>
</table>

</details>

---

## 为什么选择 mugsun-boot

- **前沿且干净的技术基线**：基于 **JDK 25**、**Spring Boot 4.1.4** 与纯 **Jackson 3**（`tools.jackson.*`，Maven Enforcer 强制禁止 Jackson 2 桥接包），集成 MyBatis-Flex、Sa-Token、JetCache 与 [mugsun-core](https://github.com/mugsun/mugsun-core) `2.0.0`。
- **单可执行 JAR 模块化单体**：全仓 **5 个 Maven 模块**（`1,001` 个主源类、`119` 个 REST 控制器、`1,964` 个测试方法）；**GIS、埋点分析、AI** 既支持打包期按 Maven Profile 裁剪，也支持运行期环境变量开关。
- **七种主库、六套方言**。选型前可先查阅[原生空间、向量检索与迁移步骤](#七库能力与迁移顺序)。
- **生产级安全与工程护栏**：内置国密 **SM2 / SM3 / SM4-GCM**、并发有界 **Argon2id**、**SM3+SM2 防篡改审计哈希链**、Fail-Closed 多租户隔离，以及三阶段 OIDC 质量门禁（12 个核心安全类 **PITest 100% 变异覆盖** + jqwik 属性测试 + Sigstore 溯源证明）。

---

## 60 秒快速体验

仅需安装 Docker（Compose v2.17+）。三条命令即可在容器内拉起 PostgreSQL（PostGIS + pgvector）、Redis、后端与管理后台：

```bash
git clone https://github.com/mugsun/mugsun-boot.git && cd mugsun-boot
docker compose -f docker-compose.full.yml up -d --build
docker compose -f docker-compose.full.yml run --rm init show
```

1. 最后一条命令打印首次启动自动生成的管理员口令（Compose 内无任何默认弱口令，口令与 SM2/SM4 密钥均隔离保存在 `0600` 权限的 Docker 卷中）。
2. 浏览器访问 <http://127.0.0.1:8088>，使用账号 `admin` 登录。默认仅绑定本机回环地址，局域网访问请在启动前设置 `MUGSUN_HTTP_BIND=0.0.0.0`。
3. 本套命令每周由 [Docker Smoke CI](https://github.com/mugsun/mugsun-boot/actions/workflows/compose-full.yml) 从零验证（含容器冷启动、登录与首条埋点上报）；生产部署请阅读[配置指南](https://mugsun.com/boot/configuration)与[上线安全清单](https://mugsun.com/boot/security-checklist)。
4. **预构建多架构镜像（`linux/amd64` / `linux/arm64`）**：可直接拉取 `docker pull ghcr.io/mugsun/mugsun-boot:2.0.0`（Kubernetes 生产部署见 [Helm Chart](./deploy/k8s/helm/mugsun-boot/README.md)，默认即使用 `ghcr.io/mugsun/mugsun-boot:2.0.0`）。

### `demo.mugsun.com` 演示站一键部署

面向 2C4G 云主机的零编译只读演示站部署套件（见 [`deploy/demo/README.md`](./deploy/demo/README.md)）：直接拉取 GHCR `2.0.0` 多架构预构建镜像，集成 Caddy 2 自动 HTTPS、`prod,demo` 应用+数据库双层只读防护与 `reset-demo.sh` 定时一键重置：

```bash
./deploy/demo/deploy-demo.sh --domain demo.mugsun.com
# 每 2 小时全量重置（支持 --soft 1 秒零停机轻量重置）
./deploy/demo/reset-demo.sh --env-file ~/.mugsun-demo.env
```

<details>
<summary><strong>本地源码开发（JDK 25 + Maven 3.9+）与健康探活</strong></summary>

依赖的 [mugsun-core](https://github.com/mugsun/mugsun-core) `2.0.0` 已发布至 Maven Central，构建时自动下载。请在仓库根目录执行（构建务必带 `-am`，避免取到本地旧快照）：

```bash
git clone https://github.com/mugsun/mugsun-boot.git && cd mugsun-boot
docker compose up -d    # 启动本地开发依赖：PostgreSQL 5432、Redis 6379
./mvnw -pl mugsun-boot-server -am package -DskipTests
export MUGSUN_INIT_PASSWORD='<your-admin-password>'
java -jar mugsun-boot-server/target/mugsun-boot.jar --spring.profiles.active=dev
```

执行探活请求确认服务就绪：

```bash
curl http://localhost:8080/ping
```

- OpenAPI 接口文档位于 <http://localhost:8080/swagger-ui/index.html>（`prod` 配置下自动关闭）。
- `MUGSUN_INIT_PASSWORD` 仅在首次建库创建 `admin` 时生效；`prod` 环境下未配置将拒绝启动。
- 管理后台源码位于 [mugsun-pc](https://github.com/mugsun/mugsun-pc)，执行 `pnpm dev` 启动后访问 <http://localhost:3006>。
- 本地个性化覆盖写入 `config/application-local.yml`（模板见同目录 `application-local.yml.example`，已忽略入库）。
- 端口冲突时可通过 `MUGSUN_DB_PORT` / `MUGSUN_REDIS_PORT` 统一改绑；`dev` 模式下连不上 Redis 会告警并降级为进程内存储（设置 `mugsun.redis.mode=redis` 可禁止降级，生产强制要求 Redis）。

| 开发环境变量 | 作用 |
| --- | --- |
| `MUGSUN_DB_HOST` `MUGSUN_DB_PORT` `MUGSUN_DB_NAME` | 主库地址、端口与库名 |
| `MUGSUN_DB_USERNAME` `MUGSUN_DB_PASSWORD` `MUGSUN_DB_URL` | 主库凭据或完整 JDBC URL |
| `MUGSUN_REDIS_HOST` `MUGSUN_REDIS_PORT` | Redis 地址（默认使用 3 号库） |
| `TRACK_JDBC_URL` | 独立 PostgreSQL 埋点库 `mugsun_track` 的连接地址 |
| `MUGSUN_FRONT_URL` | 管理后台地址，用于 CORS 与 OAuth 回调（默认 `http://localhost:3006`） |

> `prod` 环境使用 `JDBC_URL`、`REDIS_HOST` 等生产变量，详见[配置指南](https://mugsun.com/boot/configuration)；无 Docker 时可参考 `scripts/init-db.sql` 手工建库。

</details>

<details>
<summary><strong>Docker Compose 进阶启动选项（端口 / 时区 / 网段 / 本地前端联调）</strong></summary>

| 需求 | 做法 |
| --- | --- |
| 修改访问端口 | 启动前设置 `MUGSUN_HTTP_PORT`（默认 `8088`） |
| 允许外部访问 | 启动前设置 `MUGSUN_HTTP_BIND=0.0.0.0`（默认 `127.0.0.1`） |
| 修改时区 | 启动前设置 `MUGSUN_TZ`（默认 `Asia/Shanghai`，如 `MUGSUN_TZ=UTC`） |
| 避开网段冲突 | 设置 `MUGSUN_NET_PREFIX` 前三段（默认 `172.30.88`，如 `10.88.0`）；已启动过请先 `down`（不带 `-v`）再起 |
| 查看就绪提示 | `docker compose -f docker-compose.full.yml logs ready` |
| 清空数据重来 | `docker compose -f docker-compose.full.yml down -v`（会同时清除数据与密钥卷） |
| 联调本地前端源码 | 平级放置 `mugsun-pc`，启动时指定 `MUGSUN_PC_SRC=../mugsun-pc` |
| 固定数据库镜像摘要 | 设置 `MUGSUN_PG_IMAGE=ghcr.io/mugsun/postgis-pgvector@sha256:...`（默认拉取多架构 `16-3.4`） |

</details>

---

## 系统架构

```mermaid
flowchart LR
    PC["管理后台<br/>mugsun-pc"]
    WEB["业务页面<br/>@mugsun/track-web"]

    subgraph BOOT["mugsun-boot（单可执行 JAR · Spring Boot 4.1 + JDK 25）"]
        CORE["core<br/>RBAC · 多租户 · 工作流 · 开放平台 · 国密审计"]
        TRACK["track（可选）<br/>埋点聚合 · Web Vitals · 会话回放"]
        GIS["gis（可选）<br/>图层 · 空间查询 · 矢量瓦片"]
        AI["ai（可选）<br/>模型网关 · 知识库 · Spring AI"]
    end

    PG[("PostgreSQL 16（默认）<br/>PostGIS + pgvector")]
    REDIS[("Redis 7<br/>会话 · 缓存 · 限流")]

    PC -->|"/api"| BOOT
    WEB -->|"/track/collect"| TRACK
    BOOT --> PG
    BOOT --> REDIS
```

---

## 核心能力全景

| 领域 | 核心能力 |
| --- | --- |
| 账号与 RBAC 权限 | 用户、角色、部门、岗位；菜单与按钮权限全数据化配置，行级数据权限按角色动态裁剪。 |
| 多租户隔离 | 共享库按 `tenant_id` 自动隔离（支持租户套餐与独立数据源扩展），无上下文 Fail-Closed 拦截。 |
| 审批工作流 | 基于 Warm-Flow，支持可视化流程设计、条件分支、并行网关、会签与回退。 |
| 代码生成与低代码表单 | 基于真实表结构一键生成后端代码、管理后台页面与菜单 SQL；支持拖拽表单与在线 CRUD。 |
| 开放平台 | 内置 OAuth2（含 PKCE）与 API Key 双鉴权体系，支持作用域授权与签名验权。 |
| 消息通知与文件存储 | 站内信、短信、邮件多渠道模板热更新；附件支持本地存储、MinIO 与阿里云 OSS。 |
| 定时任务与审计日志 | 对接 PowerJob 分布式调度；登录、接口访问与操作日志分表落库，操作日志防篡改验签。 |
| 埋点分析（可选） | 接收 [@mugsun/track-web](https://github.com/mugsun/mugsun-track) 事件，提供独立 `mugsun_track` 看板、错误问题单、Web Vitals 与会话回放。 |
| GIS 空间引擎（可选） | 二三维图层与 Java 空间查询。PostgreSQL + PostGIS 另支持原生空间查询与 `ST_AsMVT` 矢量瓦片。 |
| AI 平台（可选） | 多模型接入、应用编排与 OpenAI 兼容对话接口。PostgreSQL + pgvector 支持内置向量检索。业务代码可注入 `ChatClient.Builder`（见 [Spring AI 接入](./docs/Spring-AI接入.md)）。 |

更多业务说明见[功能特性文档](https://mugsun.com/boot/features/)与[行为验证码说明](https://mugsun.com/pc/captcha)。

---

## 5 大 Maven 模块与按需裁剪

| 模块目录 | 定位与职责 | 代码规模 |
| --- | --- | --- |
| `mugsun-boot-core` | 核心业务：账号权限、多租户、工作流、代码生成、表单、开放平台、消息文件、国密与审计 | 717 主类 / 81 控制器 |
| `mugsun-boot-gis` | 可选模块：图层管理、场景配置、空间分析（JTS / GeographicLib / PostGIS）与 MVT 瓦片 | 59 主类 / 9 控制器 |
| `mugsun-boot-track` | 可选模块：埋点事件采集、聚合看板、错误监控、路径分析与会话回放 | 103 主类 / 9 控制器 |
| `mugsun-boot-ai` | 可选模块：大模型网关、知识库向量检索、应用编排与受控 Spring AI 能力 | 122 主类 / 20 控制器 |
| `mugsun-boot-server` | 装配壳：不含业务代码，按 Maven Profile 将上述模块与数据库驱动组装为单个 `mugsun-boot.jar` | 装配与全链路集成测试 |

### 构建期裁剪（Maven Profile）与运行期开关

```bash
# 示例：仅打核心模块（不含 GIS / 埋点 / AI）；自定义组合须显式关闭 '!full'
./mvnw -pl mugsun-boot-server -am package -DskipTests -Pbasic,'!full'

# 示例：全量模块 + MySQL 8 驱动与 Flyway 扩展
./mvnw -pl mugsun-boot-server -am package -DskipTests -Pfull,mysql
```

| 配置方式 | 参数 / 变量 | 作用 |
| --- | --- | --- |
| 装配 Profile | `full`（默认）/ `basic` / `gis-only` / `track-only` / `ai-only` | 控制打入 `mugsun-boot.jar` 的业务模块（非 `full` 须附带 `'!full'`） |
| 驱动 Profile | `mysql` / `kingbase` / `dameng` / `oracle` / `sqlserver` | 按需追加对应数据库 JDBC 驱动与 Flyway 方言插件 |
| 质量 Profile | `fast` / `coverage` / `mutation` | 极速并行单测 / JaCoCo 覆盖率 / PITest 100% 变异测试 |
| 运行期开关 | `MUGSUN_GIS_ENABLED` / `MUGSUN_TRACK_ENABLED` / `MUGSUN_AI_ENABLED` | 无需重新打包即可启停模块（严格接受 `true` 或 `false`） |

开关规则见[架构设计](https://mugsun.com/guide/architecture)，模块化装配边界见[可选模块设计说明](./docs/可选模块装配.md)。

### 一键自定义包名与模块裁剪 CLI

零外部依赖的 Python 3 脚手架 [`scripts/customize.py`](./scripts/customize.py)，一键将仓库重写为业务自有 Maven 坐标与 Java 根包名（完整保留上游 `com.mugsun:mugsun-bom:2.0.0` 与 `mugsun-starter-*` 依赖）、裁剪不需要的可选模块（`gis` / `track` / `ai`）与数据库方言，并同步更新 `Spring AutoConfiguration.imports`、`@MapperScan`、`logback-spring.xml`、`Dockerfile` 与 Helm Chart：

```bash
# 仅保留 core + ai + server，锁定 PostgreSQL 方言并生成独立工程
python3 scripts/customize.py \
  --group-id com.acme.erp --artifact-id acme-erp --name "Acme ERP" \
  --package com.acme.erp --modules ai --db postgresql --output /tmp/acme-erp

# 仅保留 core + server（裁剪全部可选模块），锁定 MySQL 8 方言，先预览不写盘
python3 scripts/customize.py \
  --group-id io.demo.ops --artifact-id ops-platform \
  --modules none --db mysql --dry-run
```

支持 `--interactive` 交互式引导与 `--force` 覆盖非空目录；生成的工程可直接运行 `./mvnw -B -Pfast test`。

---

## 七库能力与迁移顺序

七种主库共用六套 SQL，人大金仓使用 PostgreSQL 目录。表中列出本项目支持的能力。

| 主库 | 迁移目录 | Maven Profile 或接入方式 | GIS 原生空间 | AI 内置向量 |
| --- | --- | --- | --- | --- |
| PostgreSQL 16（默认） | [`db/migration`](./mugsun-boot-core/src/main/resources/db/migration/README.md) | 内置驱动 | PostGIS | pgvector |
| 人大金仓 KingbaseES 9 | [`db/migration`](./mugsun-boot-core/src/main/resources/db/migration/README.md) | `-Pkingbase`（PG 兼容） | 无 | 无 |
| MySQL 8.0.13+ / 8.4 | [`db/migration-mysql`](./mugsun-boot-core/src/main/resources/db/migration-mysql/README.md) | `-Pmysql` | 无 | 无 |
| 达梦 DM8 | [`db/migration-dm`](./mugsun-boot-core/src/main/resources/db/migration-dm/README.md) | `-Pdameng` | 无 | 无 |
| openGauss 5.1 / 6.0 | [`db/migration-og`](./mugsun-boot-core/src/main/resources/db/migration-og/README.md) | 关闭 Flyway，手工 `gsql` | 无 | 无 |
| Oracle 23c（19c+） | [`db/migration-oracle`](./mugsun-boot-core/src/main/resources/db/migration-oracle/README.md) | `-Poracle` | 无 | 无 |
| SQL Server 2022 | [`db/migration-sqlserver`](./mugsun-boot-core/src/main/resources/db/migration-sqlserver/README.md) | `-Psqlserver` | 无 | 无 |

- **GIS** 仅 PostgreSQL + PostGIS 支持原生空间表 `gis_feature`。openGauss、MySQL、达梦、
  Oracle 和 SQL Server 的脚本不建此表，空间查询可在 Java 层执行。V20 更新 `gis_layer`，所有方言都要执行。
- **AI 内置向量检索**仅支持 PostgreSQL + pgvector。先安装 pgvector 并启用 `vector` 扩展，
  **再执行 V1**。扩展不可用时，V1 创建的 `ai_kb_vector` 没有 `embedding` 列，事后安装不会自动补列。
  openGauss 的 `ai_kb_vector` 也没有 `embedding` 列。
- **openGauss** 必须设置 `spring.flyway.enabled=false`，用 `DBCOMPATIBILITY 'PG'` 建库，
  再用 `gsql` 手工迁移。详见[信创国产库适配指南](./docs/信创国产库适配指南.md)。

### 主库手工迁移顺序

新库在所选方言目录按 **V1 → V18 → V19 → V20 → V21** 逐份执行，确认成功再继续。
升级库先核对迁移记录，只补未执行的版本。已启用 Flyway 的库由 Flyway 执行，避免手工重复导入。

**PostgreSQL 在 V1 后、V18 前检查 V17**。仅当 PostGIS 和 `gis_feature` 都存在时，
按 [`V17__gis_feature_wrap_index`](./mugsun-boot-core/src/main/java/db/migration/V17__gis_feature_wrap_index.java)
这项 Java 迁移的条件，在事务外执行等价的 `CONCURRENTLY` 索引操作。否则跳过 V17。

1. `V1__baseline.sql`
2. `V18__dba_perf_indexes.sql`
3. `V19__tenant_audit_chain.sql`
4. `V20__gis_feature_digest.sql`
5. `V21__phase4_security_ai_hardening.sql`

上线前核对 V20 的 `gis_layer.feature_digest`
和 V21 的 `sys_user.session_epoch`、`ai_bill.request_id`。
已发布迁移由 CI 按 `db/RELEASED-0.2.sha256` 校验，禁止修改原文件。

### 独立埋点库

默认推荐用 `TRACK_JDBC_URL` 连接独立 PostgreSQL 库 `mugsun_track`。当前埋点写入仅支持 PostgreSQL，
MySQL 埋点脚本仅作结构对照。不要直接复用主库。无需埋点时设置 `mugsun.track.enabled=false`。

手工部署[埋点库](./mugsun-boot-track/src/main/resources/db/track/migration/)时，
按 **T1 → T4 → T5 → T6 → T7** 执行。T4 是 Java 迁移，等价并发索引操作须在事务外执行。
上线前核对 T6 分片表、两处 512 字符对象键和 T7 按应用区分的索引。

---

## 安全底座与工程质量门禁

| 维度 | 落地机制 |
| --- | --- |
| **国密全栈（SM2 / SM3 / SM4）** | 登录/改密/找回密码走 **SM2** 非对称传输（解密失败归一防预言机）；敏感字段、数据源口令与 API 报文支持 **SM4-GCM** 认证加密；支持 **SM3** 摘要与盲索引检索。 |
| **口令与多因子认证** | 并发有界 **Argon2id** 密码编码器（兼容历史 BCrypt 并登录透明升级）；支持 TOTP 双因子与 10 组 Argon2id 哈希一次性恢复码；内置[行为验证码](https://mugsun.com/pc/captcha)与 TLS 明文口令守卫。 |
| **防篡改审计哈希链** | 操作日志 `sys_oper_log` 按 `SM3(规范字段 ‖ prev_hash)` 串联并逐条 **SM2** 签名，支持一键全链验签并精确定位首个被篡改记录；等保 2.0 三级映射见 [docs/security](./docs/security/等保2.0三级条款映射.md)。 |
| **架构与依赖守卫** | 12 项架构守卫测试（`com.mugsun.boot.arch`）守护租户边界、生产同构 Jackson 3、模块开关与仓库整洁度；Maven Enforcer 强制禁用 Jackson 2 桥接包、`io.modelcontextprotocol*` 及非白名单 Spring AI 包（仅放行 4 个受控核心包）。 |
| **三阶段 OIDC 质量门禁** | [quality-gate.yml](./.github/workflows/quality-gate.yml)：**Stage 1** 执行全量单测、JaCoCo、SpotBugs + FindSecBugs、**jqwik** 属性测试及 12 个核心安全类 **PITest 100% 变异覆盖**；**Stage 2** 由受信任 `main` 策略执行 Trivy（漏洞/密钥/误配）、CycloneDX SBOM 与 Semgrep SAST；**Stage 3** 通过 **Sigstore OIDC** 为 `main` 产出的证据清单与 SBOM 签发构建溯源证明；另有 [ci.yml](./.github/workflows/ci.yml) 与 [repo-checks.yml](./.github/workflows/repo-checks.yml) 执行全历史 Gitleaks 密钥扫描与工作流校验。 |
| **千万级数据压测** | 全链路数据库分规模延迟、并发吞吐与长稳压测报告见[压测基准](https://mugsun.com/guide/benchmark)。 |

---

## 使用须知

- 当前稳定版本为 **`v2.0.0`**，升级前请查阅[更新日志](./CHANGELOG.md)与[升级指南](https://mugsun.com/boot/upgrade)。
- 公开只读演示站部署请使用 [`deploy/demo/`](./deploy/demo/README.md) 套件（2C4G 云主机零编译、Caddy 自动 HTTPS、应用+数据库双层只读与定时重置）；本地试用推荐使用上方 3 条 Docker Compose 命令。
- 分布式定时任务需自行部署 PowerJob Server 并设置 `POWERJOB_ENABLED=true`（默认 Compose 未包含它）。

---

## Mugsun 开源生态

| 仓库 | 版本 | 定位 |
| --- | --- | --- |
| **[mugsun-boot](https://github.com/mugsun/mugsun-boot)** | **`v2.0.0`** | **Spring Boot 4 + JDK 25 模块化后端（权限、多租户、工作流、埋点、GIS、AI，六库方言）** |
| [mugsun-pc](https://github.com/mugsun/mugsun-pc) | `v2.0.0` | Vue 3.5 + Vite 7 + Element Plus 管理后台，动态菜单权限与亮暗双主题 |
| [mugsun-core](https://github.com/mugsun/mugsun-core) | `v2.0.0` | Maven Central 公共基座（JDK 25 BOM + 零 Spring 工具包 + 17 个 Spring Boot 4 Starter） |
| [mugsun-track](https://github.com/mugsun/mugsun-track) | `v1.0.0` | 自托管浏览器埋点 SDK（`@mugsun/track-web`，行为、Web Vitals、错误与会话回放） |
| [mugsun-uniappx-ui](https://github.com/mugsun/mugsun-uniappx-ui) | `v1.1.1` | 原生 uni-app x 蒸汽模式五端 UI 组件库（151 个组件 + 9 套场景模板） |
| [mugsun-docs](https://github.com/mugsun/mugsun-docs) | `v2.0.0` | 双语文档站 [mugsun.com](https://mugsun.com/) 与 `llms.txt` 源码 |
| [mugsun-skills](https://github.com/mugsun/mugsun-skills) | `v2.0.0` | 19 套 Agent Skills + 统一 MCP 与实时钩子（规划、设计、多库迁移、蒸汽 UI、TDD、巡检与审查） |

---

> ⭐ **100% MIT 开源，无加密包、无商业墙。** 如果这个项目帮你的团队省下了搭建与踩坑时间，欢迎点亮右上角的 **Star**，或在 [Issues](https://github.com/mugsun/mugsun-boot/issues) 提出建议与需求。

## 参与贡献与许可

- 提交前请阅读[贡献指南](./CONTRIBUTING.md)；涉及库表变更请遵循[迁移脚本说明](./mugsun-boot-core/src/main/resources/db/migration/README.md)（已发布基线与脚本不可修改，后续按同号六方言新增）。
- 安全漏洞请按 [SECURITY.md](https://github.com/mugsun/.github/blob/main/SECURITY.md) 私下报告，切勿开启公开 Issue。
- 本项目采用 [MIT](./LICENSE) 协议开源，第三方组件声明见 [NOTICE](./NOTICE)。
- 社区致谢：感谢 [LINUX DO](https://linux.do/) 社区的技术交流与支持。
