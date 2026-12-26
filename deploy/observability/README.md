# Mugsun Boot 全栈可观测性（Metrics + Traces + Logs）

本目录提供面向 `mugsun-boot` 的一键可观测性监控栈，涵盖 **Prometheus + Grafana + Tempo + Loki + Alloy**，预置三套生产仪表盘、核心告警规则以及指标 / 链路 / 日志三向联动配置。

## 组件与端口（默认仅绑 `127.0.0.1`）

| 组件 | 镜像版本 | 默认端口 | 作用 |
| --- | --- | --- | --- |
| Prometheus | `prom/prometheus:v3.2.1` | `127.0.0.1:9090` | 抓取 `/actuator/prometheus` 指标并评估 `mugsun-boot-alerts.yml` |
| Grafana | `grafana/grafana:11.5.2` | `127.0.0.1:3000` | 可视化面板（预置 3 套仪表盘 + 三向联动数据源） |
| Grafana Tempo | `grafana/tempo:2.7.2` | `3200` / `4317` (gRPC) / `4318` (HTTP) | 接收 OpenTelemetry OTLP 链路追踪数据并生成 Span Metrics |
| Grafana Loki | `grafana/loki:3.4.2` | `127.0.0.1:3100` | 结构化日志存储（TSDB v13 + Structured Metadata） |
| Grafana Alloy | `grafana/alloy:v1.7.5` | `127.0.0.1:12345` | 采集 `logs/*.log`（ECS JSON / 纯文本兼容）并推送至 Loki |

## 1. 快速启动

本编排不内置弱口令默认值，启动前必须通过环境变量指定强口令 `MUGSUN_GRAFANA_PASSWORD`：

```bash
# 在 mugsun-boot 仓库根目录执行
export MUGSUN_GRAFANA_PASSWORD='<请设置至少12位强口令>'
docker compose -f deploy/observability/docker-compose.observability.yml up -d
```

打开浏览器访问：
- Grafana：`http://127.0.0.1:3000`（账号默认为 `admin`，可通过 `MUGSUN_GRAFANA_USER` 修改）
- Prometheus：`http://127.0.0.1:9090`（`Status -> Targets` / `Alerts` 查看抓取与告警状态）
- Alloy UI：`http://127.0.0.1:12345`

## 2. 接入 `mugsun-boot`（指标、链路与 ECS JSON 日志）

### 2.1 启用结构化 JSON 日志与 OTLP 链路导出

启动 `mugsun-boot` 时导出以下环境变量即可自动对接本地 Tempo 与 Alloy/Loki：

```bash
export MUGSUN_LOG_FORMAT=json
export MUGSUN_OTLP_ENABLED=true
export MUGSUN_OTLP_ENDPOINT=http://127.0.0.1:4318/v1/traces
```

- **日志采集**：Alloy 默认挂载仓库根目录 `logs/`（可通过 `MUGSUN_LOG_DIR` 覆盖），自动解析 ECS JSON 的 `log.level`、`service.name`、`trace.id`、`span.id`（同时兼容纯文本 `%5p [%X{traceId}]`）。
- **三向联动**：在 Grafana 中已预置数据源互链：
  - **Metrics → Traces**：Prometheus Exemplars 通过 `trace_id` 跳转至 Tempo。
  - **Traces → Logs / Metrics**：Tempo 面板点击 `Logs for this span` 自动检索 Loki 中同一 `trace_id` 日志，并可直达接口请求率与 5xx 曲线。
  - **Logs → Traces**：Loki 日志中提取的 `trace_id` 自动渲染为可点击链接，一键跳回 Tempo 完整调用链。

### 2.2 Prometheus 抓取 `/actuator/prometheus` 鉴权说明

`/actuator/prometheus` 默认受 `ActuatorAuthFilter` 门控（要求已登录且具备 `sys:monitor:list` 权限）：
1. 本地开发：获取具备 `sys:monitor:list` 权限的 Bearer Token 写入本地只读文件（权限 `0600`），在 `docker-compose.observability.yml` 挂载至 `/run/secrets/mugsun-monitor-token:ro`，并在 `prometheus.yml` 中取消 `authorization` 段注释后重载 Prometheus（`curl -X POST http://127.0.0.1:9090/-/reload`）。
2. 与 `docker-compose.full.yml` 同网段联动：将 `prometheus.yml` 中抓取目标改为 `172.30.88.12:8080` 并接入 `mugsun-full_default` 网络。

## 3. 预置仪表盘与告警规则

### 仪表盘（位于 Grafana 文件夹 `Mugsun Boot`）
1. **Mugsun Boot - Service Overview** (`mugsun-boot-overview.json`)：在线实例数、HTTP RPS、P50/P95/P99 延迟、5xx 错误率、Top 10 慢接口、JVM 堆与 GC、Java 21 虚拟线程 Pin 事件及 HikariCP 池概览。
2. **Mugsun Boot - Resilience & Security** (`mugsun-boot-resilience-security.json`)：Resilience4j 熔断器状态/调用结果/失败率/重试、`/auth/*` 认证吞吐、429 限流与舱壁保护、Argon2id/KDF 并发信号量与过载拒绝。
3. **Mugsun Boot - Database & Cache** (`mugsun-boot-db-cache.json`)：多数据源 HikariCP 连接与等待/占用耗时、Redis Lettuce 命令延迟与吞吐、JetCache/Spring Cache 命中率、Flyway 启动就绪耗时与 Actuator 健康监控。

### 核心告警规则（`mugsun-boot-alerts.yml`）
- `PodDown`：实例连续 1 分钟不可抓取
- `HighErrorRate5xx`：5 分钟窗口 HTTP 5xx 错误率 > 5%（持续 3 分钟）
- `HighP99Latency`：HTTP P99 延迟 > 1.5s（持续 5 分钟）
- `HikariPoolExhausted`：数据库连接池存在排队线程或活跃率 > 90%（持续 2 分钟）
- `JvmMemoryPressure`：JVM 堆使用率 > 85%（持续 5 分钟）
- `CircuitBreakerOpen`：任意 Resilience4j 熔断器进入 `open` 状态超过 1 分钟

## 4. 配置校验命令

```bash
MUGSUN_GRAFANA_PASSWORD=local-check-only \
  docker compose -f deploy/observability/docker-compose.observability.yml config --quiet
```
