# Mugsun 公开只读演示站一键部署指南 / Public Demo Deployment Guide

面向 `demo.mugsun.com` 的开箱即用生产部署套件：零 Maven / Node 编译（直接拉取 GHCR `1.1.0` 多架构预构建镜像）、Caddy 自动 HTTPS、应用与数据库双层只读防护、支持定时一键重置。

Turnkey production kit for `demo.mugsun.com`: zero Maven/Node compilation (prebuilt GHCR `1.1.0` multi-arch images), automatic HTTPS via Caddy 2, dual-layer read-only protection, and scheduled one-command reset.

---

## 1. 架构与资源预算 / Architecture & Sizing

```text
Internet (80/443 HTTPS)
  └─▶ caddy (.11, 128m)      Auto-HTTPS, HSTS, security headers, 25MB API cap, WebSocket/SSE
        └─▶ pc (.10, 128m)   mugsun-pc Nginx (non-root), enforce CSP, trusts .11/32 only
              └─▶ boot (.12, 1280m)  mugsun-boot (prod,demo), trusts .10/32 only
                    ├─▶ postgres (.13, 768m)  PG 16 + PostGIS + pgvector (max_connections=30)
                    └─▶ redis (.14, 192m)     Redis 7 (DB 4 isolated, 128mb allkeys-lru)
```

| 规格 / Tier | 适用场景 / Target | 说明 / Notes |
| --- | --- | --- |
| **2 vCPU / 4 GB RAM**（最低 / Min） | 公开体验站 | 全栈内存上限合计 ~2.5 GB，稳态实占约 1.0–1.4 GB；零本地编译 |
| **4 vCPU / 8 GB RAM**（推荐 / Rec） | 高并发推广期 | 可按需调大 `DEMO_BOOT_MEM_LIMIT` 与 `MUGSUN_DEMO_MAX_LOGIN_COUNT` |

---

## 2. 两分钟上线 / Quick Deploy (~2 Minutes)

### 前置条件 / Prerequisites
1. Linux VPS（x86_64 或 arm64），已安装 Docker Engine 与 Docker Compose v2.17+，开放防火墙 TCP `80` / `443`（可选 UDP `443` 启用 HTTP/3）。
2. 将域名 DNS **A 记录**（如 `demo.mugsun.com`）指向 VPS 公网 IP。

### 一条命令部署 / One-Command Deploy

```bash
git clone https://github.com/mugsun/mugsun-boot.git
cd mugsun-boot
./deploy/demo/deploy-demo.sh --domain demo.mugsun.com
```

脚本自动完成（重复执行完全幂等）：
1. 校验 Docker、端口与依赖文件，在仓库外生成 `0600` 权限的 `~/.mugsun-demo.env` 与三组 32 位随机低权限数据库口令。
2. 直接拉取 `ghcr.io/mugsun/mugsun-boot:1.1.0`、`ghcr.io/mugsun/mugsun-pc:1.1.0`、`ghcr.io/mugsun/postgis-pgvector:16-3.4`、`redis:7-alpine` 与 `caddy:2-alpine`（均钉版/digest）。
3. 按序执行：`init` → `postgres/redis` → `boot-migrate` → `demo-accounts` → `demo-prepare` → `boot` → `pc` → `caddy`。
4. 等待 `/api/actuator/health` 返回 `UP` 与管理台首页 `HTTP 200`，输出访问地址、登录凭据与重置命令。

---

## 3. 安全与只读保障 / Security & Read-Only Guarantees

| 防护层 / Layer | 机制 / Mechanism |
| --- | --- |
| **应用层写拦截** | `prod,demo` 激活 `DemoReadOnlyFilter`：默认拒绝全部非白名单 `POST/PUT/DELETE/PATCH` 及 `_method` / `X-HTTP-Method-Override` 伪装，返回 `HTTP 403` + `{"errorCode":"DEMO_READONLY"}` |
| **数据库最小权限** | `mugsun_demo_ro` 仅授业务库 `SELECT`；`mugsun_demo_log` 仅授 5 张日志表 `INSERT` 与审计链头更新；`mugsun_demo_track` 仅授埋点库 `SELECT/INSERT`（默认关闭埋点采集） |
| **边缘与防刷** | Caddy 剥离伪造 `X-Forwarded-For`；`pc` 仅信任 `.11/32` 并开启 `enforce` CSP（报告至 `/api/csp-report`）；`boot` 按真实访客 IP 限流（登录 20 次/分、导出并发 2）与按 IP 隔离登录锁 |
| **密钥与凭据** | 口令与国密密钥分卷按服务 `0600` 隔离，绝不写入 Git 或容器日志；`demo-prepare` 清除 `admin` 的 `must_change_password` 标记，避免与只读模式形成改密死锁 |

验证只读拦截（任一写接口应返回 `403` 与 `DEMO_READONLY`）：

```bash
curl -fsS https://demo.mugsun.com/api/actuator/health
curl -s -w '\nHTTP %{http_code}\n' -X POST https://demo.mugsun.com/api/system/user/submit \
  -H 'Content-Type: application/json' -d '{}'
```

---

## 4. 定时重置 / Scheduled Reset

`reset-demo.sh` 支持两种模式，自带并发锁，保留 TLS 证书卷与密钥卷、无需重建镜像：

```bash
# 完整干净重置（默认：重建库 + boot-migrate + demo-accounts + 清空 Redis DB 4 + 健康验收，约 20–30s）
./deploy/demo/reset-demo.sh --env-file ~/.mugsun-demo.env

# 零停机轻量重置（仅清空演示日志表与 Redis DB 4，约 1s）
./deploy/demo/reset-demo.sh --env-file ~/.mugsun-demo.env --soft
```

### Cron（每 2 小时执行一次完整重置 / Every 2 Hours）

```cron
0 */2 * * * /opt/mugsun-boot/deploy/demo/reset-demo.sh --env-file /root/.mugsun-demo.env >> /var/log/mugsun-demo-reset.log 2>&1
```

### Systemd Timer（推荐 / Recommended）

```ini
# /etc/systemd/system/mugsun-demo-reset.service
[Unit]
Description=Reset Mugsun public demo database and Redis
After=docker.service
Requires=docker.service

[Service]
Type=oneshot
ExecStart=/opt/mugsun-boot/deploy/demo/reset-demo.sh --env-file /root/.mugsun-demo.env
```

```ini
# /etc/systemd/system/mugsun-demo-reset.timer
[Unit]
Description=Run Mugsun demo reset every 2 hours

[Timer]
OnCalendar=00/2:00:00
RandomizedDelaySec=60
Persistent=true

[Install]
WantedBy=timers.target
```

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now mugsun-demo-reset.timer
sudo systemctl list-timers mugsun-demo-reset.timer
```

---

## 5. 本地 HTTP 冒烟与清理 / Local HTTP Smoke Test

无需域名与 80/443 端口，使用独立项目名、隔离网段与端口即可在任意本机端到端验证：

```bash
./deploy/demo/deploy-demo.sh --local \
  --http-port 18088 --https-port 18443 --pc-local-port 18089 \
  --project mugsun-demo-e2e --net-prefix 172.30.98 --env-file /tmp/mugsun-demo-e2e.env

# 验证重置流程
./deploy/demo/reset-demo.sh --env-file /tmp/mugsun-demo-e2e.env --project mugsun-demo-e2e

# 彻底清理（不影响本机其他容器）
docker compose -p mugsun-demo-e2e --env-file /tmp/mugsun-demo-e2e.env \
  -f docker-compose.full.yml -f docker-compose.demo.yml -f deploy/demo/docker-compose.prod.yml \
  down -v
rm -f /tmp/mugsun-demo-e2e.env
```
