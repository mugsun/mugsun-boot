<div align="center">
  <a href="https://mugsun.com/en/">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="https://mugsun.com/logo-dark.svg" />
      <source media="(prefers-color-scheme: light)" srcset="https://mugsun.com/logo.svg" />
      <img src="https://mugsun.com/logo.svg" alt="Mugsun" width="220" />
    </picture>
  </a>

  <h1>mugsun-boot</h1>

  <p>A modular Spring Boot 4.1 backend on JDK 25 with optional AI, GIS and analytics.</p>

  <p>
    <strong><a href="https://start.mugsun.com">Project Configurator</a> ·
    <a href="https://mugsun.com/en/boot/">Documentation</a></strong> ·
    <a href="https://mugsun.com/boot/">中文文档</a> ·
    <a href="#60-second-quick-start">Quick Start</a> ·
    <a href="https://demo.mugsun.com">Live Demo</a> ·
    <a href="./README.md">简体中文</a>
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
    <source media="(prefers-color-scheme: dark)" srcset="https://mugsun.com/screenshots/track/track-overview-dark-en.png" />
    <source media="(prefers-color-scheme: light)" srcset="https://mugsun.com/readme/track-overview-en.png" />
    <img src="https://mugsun.com/readme/track-overview-en.png" alt="Mugsun Admin Console Analytics Overview" width="100%" />
  </picture>
</p>

<details>
<summary><strong>Explore more real UI screenshots (auto light/dark: RBAC / AI Orchestration / Codegen / GIS)</strong></summary>

<table>
  <tr>
    <td width="50%">
      <picture>
        <source media="(prefers-color-scheme: dark)" srcset="https://mugsun.com/screenshots/pc/system-menu-dark.png" />
        <source media="(prefers-color-scheme: light)" srcset="https://mugsun.com/readme/system-menu.png" />
        <img src="https://mugsun.com/readme/system-menu.png" alt="Dynamic Menu &amp; RBAC Permissions" width="100%" />
      </picture>
      <p align="center"><sub>Dynamic Menu &amp; Button-Level RBAC Permissions</sub></p>
    </td>
    <td width="50%">
      <picture>
        <source media="(prefers-color-scheme: dark)" srcset="https://mugsun.com/screenshots/pc/ai-app-orchestration-dark.png" />
        <source media="(prefers-color-scheme: light)" srcset="https://mugsun.com/screenshots/pc/ai-app-orchestration.png" />
        <img src="https://mugsun.com/screenshots/pc/ai-app-orchestration.png" alt="AI App Orchestration &amp; Knowledge Base" width="100%" />
      </picture>
      <p align="center"><sub>AI Model Gateway, App Orchestration &amp; pgvector RAG</sub></p>
    </td>
  </tr>
  <tr>
    <td width="50%">
      <picture>
        <source media="(prefers-color-scheme: dark)" srcset="https://mugsun.com/screenshots/codegen/gen-preview-dark.png" />
        <source media="(prefers-color-scheme: light)" srcset="https://mugsun.com/screenshots/codegen/gen-preview.png" />
        <img src="https://mugsun.com/screenshots/codegen/gen-preview.png" alt="Visual Codegen &amp; Live Source Preview" width="100%" />
      </picture>
      <p align="center"><sub>Data Modeling, Full-Stack Codegen &amp; Live Preview</sub></p>
    </td>
    <td width="50%">
      <picture>
        <source media="(prefers-color-scheme: dark)" srcset="https://mugsun.com/screenshots/gis/gis-workspace-dark.png" />
        <source media="(prefers-color-scheme: light)" srcset="https://mugsun.com/screenshots/gis/gis-workspace.png" />
        <img src="https://mugsun.com/screenshots/gis/gis-workspace.png" alt="GIS 2D/3D Spatial Workspace" width="100%" />
      </picture>
      <p align="center"><sub>GIS 2D/3D Layer Workspace, Spatial Queries &amp; MVT Tiles</sub></p>
    </td>
  </tr>
</table>

</details>

---

## Why mugsun-boot

- **Modern, Clean Java Baseline**: Built on **JDK 25**, **Spring Boot 4.1.4**, and pure **Jackson 3** (`tools.jackson.*`, with Maven Enforcer banning Jackson 2 bridges), powered by MyBatis-Flex, Sa-Token, JetCache, and [mugsun-core](https://github.com/mugsun/mugsun-core) `2.0.0`.
- **Single-JAR Modular Monolith**: **5 Maven modules** (`1,001` main Java classes, `119` REST controllers, `1,964` test methods). Optional **GIS**, **Analytics**, and **AI** modules can be pruned at build time via Maven profiles or toggled at runtime via env vars.
- **Seven databases, six SQL dialects.** Compare
  [GIS, vector search and migration steps](#database-capabilities-and-migrations).
- **Defense-in-Depth & Verified Quality**: Native **SM2 / SM3 / SM4-GCM** cryptography, concurrency-bounded **Argon2id**, **SM3+SM2 tamper-evident audit hash-chain**, fail-closed multi-tenancy, and a **3-Stage OIDC Quality Gate** (**100% PITest mutation coverage** across 12 core security classes, jqwik property tests, and Sigstore provenance attestation).

---

## 60-Second Quick Start

All you need is Docker (Compose v2.17+). Launch PostgreSQL (PostGIS + pgvector), Redis, the backend, and the admin console in three commands:

```bash
git clone https://github.com/mugsun/mugsun-boot.git && cd mugsun-boot
docker compose -f docker-compose.full.yml up -d --build
docker compose -f docker-compose.full.yml run --rm init show
```

1. The last command prints the randomly generated admin password. Zero default passwords are baked in — database credentials, admin password, and SM2/SM4 keys are generated on first boot into isolated `0600` Docker volumes.
2. Open <http://127.0.0.1:8088> and sign in as `admin`. The console binds to localhost by default; set `MUGSUN_HTTP_BIND=0.0.0.0` before starting to expose it on your LAN.
3. Verified from scratch every week by [Docker Smoke CI](https://github.com/mugsun/mugsun-boot/actions/workflows/compose-full.yml) (cold boot, sign-in, and first tracked event). For production hardening, see [Configuration](https://mugsun.com/en/boot/configuration) and the [Security Checklist](https://mugsun.com/en/boot/security-checklist).
4. **Prebuilt Multi-Arch Image (`linux/amd64` / `linux/arm64`)**: Pull directly via `docker pull ghcr.io/mugsun/mugsun-boot:2.0.0` (used by default in the production [Helm Chart](./deploy/k8s/helm/mugsun-boot/README.md)).

### One-Command `demo.mugsun.com` Public Demo Deployment

Turnkey zero-compilation read-only demo kit for a 2 vCPU / 4 GB VPS (see [`deploy/demo/README.md`](./deploy/demo/README.md)): pulls prebuilt GHCR `2.0.0` multi-arch images, adds Caddy 2 Auto-HTTPS, enforces `prod,demo` dual-layer (app + PostgreSQL role) read-only protection, and ships `reset-demo.sh` for scheduled resets:

```bash
./deploy/demo/deploy-demo.sh --domain demo.mugsun.com
# Full clean reset every 2 hours (or --soft for 1s zero-downtime reset)
./deploy/demo/reset-demo.sh --env-file ~/.mugsun-demo.env
```

<details>
<summary><strong>Local Development (JDK 25 + Maven 3.9+) &amp; Health Check</strong></summary>

[mugsun-core](https://github.com/mugsun/mugsun-core) `2.0.0` is published on Maven Central and resolves automatically. Always build and run from the repository root with `-am` so local modules stay in sync:

```bash
git clone https://github.com/mugsun/mugsun-boot.git && cd mugsun-boot
docker compose up -d    # PostgreSQL on 5432, Redis on 6379
./mvnw -pl mugsun-boot-server -am package -DskipTests
export MUGSUN_INIT_PASSWORD='<your-admin-password>'
java -jar mugsun-boot-server/target/mugsun-boot.jar --spring.profiles.active=dev
```

Verify the backend is ready:

```bash
curl http://localhost:8080/ping
```

- OpenAPI UI is served at <http://localhost:8080/swagger-ui/index.html> (disabled under the `prod` profile).
- `MUGSUN_INIT_PASSWORD` seeds `admin` only on initial database creation; under `prod`, startup fails closed if unset.
- Run the admin console from [mugsun-pc](https://github.com/mugsun/mugsun-pc) with `pnpm dev` and open <http://localhost:3006>.
- Put machine-specific overrides in `config/application-local.yml` (git-ignored; see `config/application-local.yml.example`).
- Override colliding local ports via `MUGSUN_DB_PORT` / `MUGSUN_REDIS_PORT`. Under `dev`, an unreachable Redis falls back to in-process storage with a warning (set `mugsun.redis.mode=redis` to disable fallback; production requires Redis).

| Dev Env Variable | Purpose |
| --- | --- |
| `MUGSUN_DB_HOST` `MUGSUN_DB_PORT` `MUGSUN_DB_NAME` | Primary database host, port, and database name |
| `MUGSUN_DB_USERNAME` `MUGSUN_DB_PASSWORD` `MUGSUN_DB_URL` | Database credentials or full JDBC URL override |
| `MUGSUN_REDIS_HOST` `MUGSUN_REDIS_PORT` | Redis address (defaults to database index `3`) |
| `TRACK_JDBC_URL` | URL of the dedicated PostgreSQL analytics database `mugsun_track` |
| `MUGSUN_FRONT_URL` | Admin console origin for CORS & OAuth callbacks (default `http://localhost:3006`) |

> The `prod` profile reads `JDBC_URL`, `REDIS_HOST`, and related production variables — see [Configuration](https://mugsun.com/en/boot/configuration). Without Docker, see `scripts/init-db.sql` for manual DB creation.

</details>

<details>
<summary><strong>Docker Compose Startup Options (Ports / Time Zone / Subnet / Local Console)</strong></summary>

| Goal | Action |
| --- | --- |
| Change host port | Set `MUGSUN_HTTP_PORT` before starting (default `8088`) |
| Allow LAN access | Set `MUGSUN_HTTP_BIND=0.0.0.0` before starting (default `127.0.0.1`) |
| Change time zone | Set `MUGSUN_TZ` (default `Asia/Shanghai`, e.g. `MUGSUN_TZ=UTC`) |
| Avoid subnet conflict | Set `MUGSUN_NET_PREFIX` to the first three octets (default `172.30.88`, e.g. `10.88.0`); run `down` (without `-v`) first if already up |
| Print sign-in hint | `docker compose -f docker-compose.full.yml logs ready` |
| Wipe & reset stack | `docker compose -f docker-compose.full.yml down -v` (deletes data and secret volumes) |
| Build local console | Place `mugsun-pc` beside this repo and run with `MUGSUN_PC_SRC=../mugsun-pc` |
| Pin PostgreSQL image | Set `MUGSUN_PG_IMAGE=ghcr.io/mugsun/postgis-pgvector@sha256:...` (defaults to multi-arch `16-3.4`) |

</details>

---

## System Architecture

```mermaid
flowchart LR
    PC["Admin Console<br/>mugsun-pc"]
    WEB["Web App<br/>@mugsun/track-web"]

    subgraph BOOT["mugsun-boot (Executable JAR · Spring Boot 4.1 + JDK 25)"]
        CORE["core<br/>RBAC · Multi-Tenancy · Workflow · OAuth2 · Audit"]
        TRACK["track (optional)<br/>Event Analytics · Web Vitals · Session Replay"]
        GIS["gis (optional)<br/>Layers · Spatial Queries · MVT Vector Tiles"]
        AI["ai (optional)<br/>Model Gateway · RAG · Spring AI"]
    end

    PG[("PostgreSQL 16 (default)<br/>PostGIS + pgvector")]
    REDIS[("Redis 7<br/>Sessions · Cache · Rate Limit")]

    PC -->|"/api"| BOOT
    WEB -->|"/track/collect"| TRACK
    BOOT --> PG
    BOOT --> REDIS
```

---

## Core Capabilities

| Domain | Included Out of the Box |
| --- | --- |
| Accounts & RBAC | Users, roles, departments, and positions; data-driven menus, button permissions, and role-based row-level data scopes. |
| Multi-Tenancy | Shared-schema `tenant_id` isolation with tenant packages and dedicated datasource routing; fail-closed when tenant context is missing. |
| Workflow Engine | Built on Warm-Flow with visual flow graphs, conditional branches, parallel gateways, countersigning, and rollback. |
| Codegen & Low-Code Forms | Generate backend code, Vue console views, and menu SQL from database tables; drag-and-drop forms and live table CRUD. |
| Open Platform | Built-in OAuth2 (with PKCE) and API Key authentication with scoped access control. |
| Messaging & Storage | Hot-reloaded in-app, SMS, and email templates; attachments on local disk, MinIO, or Alibaba Cloud OSS. |
| Jobs & Audit Logs | Distributed jobs via PowerJob; segregated sign-in, API access, and tamper-evident operation audit logs. |
| Analytics (Optional) | Ingests [@mugsun/track-web](https://github.com/mugsun/mugsun-track) events into a dedicated `mugsun_track` database for dashboards, issue tracking, Web Vitals, and replay. |
| GIS Engine (Optional) | 2D/3D layers and Java spatial queries. PostgreSQL with PostGIS also supports native queries and `ST_AsMVT` vector tiles. |
| AI Platform (Optional) | Multi-provider LLM gateway, app orchestration, OpenAI-compatible chat and built-in vector search on PostgreSQL with pgvector. Inject `ChatClient.Builder` as described in the [Spring AI notes](./docs/Spring-AI接入.md) (Chinese). |

See [Features](https://mugsun.com/en/boot/features/) and [Behavioral Captcha](https://mugsun.com/en/pc/captcha) for full guides.

---

## 5 Maven Modules & Pluggable Toggles

| Module Directory | Responsibility | Footprint |
| --- | --- | --- |
| `mugsun-boot-core` | Core domain: RBAC, multi-tenancy, workflow, codegen, forms, OAuth2, messaging, crypto & audit | 717 classes / 81 controllers |
| `mugsun-boot-gis` | Optional: GIS layers, scenes, spatial queries (JTS / GeographicLib / PostGIS), MVT vector tiles | 59 classes / 9 controllers |
| `mugsun-boot-track` | Optional: analytics ingestion, dashboards, error issues, user journeys & session replay | 103 classes / 9 controllers |
| `mugsun-boot-ai` | Optional: LLM gateway, pgvector knowledge bases, app orchestration & guarded Spring AI | 122 classes / 20 controllers |
| `mugsun-boot-server` | Assembly shell: packages selected modules and JDBC drivers into a single executable `mugsun-boot.jar` | Packaging & full-stack ITs |

### Build-Time Profiles & Runtime Env Switches

```bash
# Example: package core only (exclude GIS / Track / AI); always add '!full' for custom profiles
./mvnw -pl mugsun-boot-server -am package -DskipTests -Pbasic,'!full'

# Example: full modules + MySQL 8 driver and Flyway plugin
./mvnw -pl mugsun-boot-server -am package -DskipTests -Pfull,mysql
```

| Mechanism | Profile / Variable | Effect |
| --- | --- | --- |
| Assembly Profiles | `full` (default) / `basic` / `gis-only` / `track-only` / `ai-only` | Select modules bundled into `mugsun-boot.jar` (combine custom profiles with `'!full'`) |
| DB Driver Profiles | `mysql` / `kingbase` / `dameng` / `oracle` / `sqlserver` | Bundle target JDBC driver and Flyway dialect extension |
| Quality Profiles | `fast` / `coverage` / `mutation` | Parallel unit tests / JaCoCo coverage / PITest 100% mutation testing |
| Runtime Switches | `MUGSUN_GIS_ENABLED` / `MUGSUN_TRACK_ENABLED` / `MUGSUN_AI_ENABLED` | Toggle optional modules without rebuilding (accepts strictly `true` or `false`) |

See [Architecture](https://mugsun.com/en/guide/architecture) and [Module Assembly Design](./docs/可选模块装配.md) (ZH) for complete switch rules.

### One-Command Package Rename & Module Pruning CLI

Zero-dependency Python 3 customizer ([`scripts/customize.py`](./scripts/customize.py)) rewrites project Maven coordinates and Java root packages (while strictly preserving upstream `com.mugsun:mugsun-bom:2.0.0` and `mugsun-starter-*` dependencies), prunes unwanted optional modules (`gis`, `track`, `ai`) and SQL dialects, and updates `AutoConfiguration.imports`, `@MapperScan`, `logback-spring.xml`, `Dockerfile`, and the Helm chart:

```bash
# Keep core + ai + server on PostgreSQL and emit a standalone project
python3 scripts/customize.py \
  --group-id com.acme.erp --artifact-id acme-erp --name "Acme ERP" \
  --package com.acme.erp --modules ai --db postgresql --output /tmp/acme-erp

# Keep core + server only on MySQL 8 and preview changes without writing
python3 scripts/customize.py \
  --group-id io.demo.ops --artifact-id ops-platform \
  --modules none --db mysql --dry-run
```

Supports `--interactive` guided prompts and `--force` overwrite; generated projects compile and pass `./mvnw -B -Pfast test` out of the box.

---

## Database capabilities and migrations

Seven primary databases share six sets of SQL scripts. KingbaseES uses the PostgreSQL
directory. The table shows which features this project supports.

| Primary database | Migration directory | Profile or setup | Native GIS | Built-in vector search |
| --- | --- | --- | --- | --- |
| PostgreSQL 16 (default) | [`db/migration`](./mugsun-boot-core/src/main/resources/db/migration/README.md) | Built-in driver | PostGIS | pgvector |
| KingbaseES 9 | [`db/migration`](./mugsun-boot-core/src/main/resources/db/migration/README.md) | `-Pkingbase` (PG compatibility) | No | No |
| MySQL 8.0.13+ / 8.4 | [`db/migration-mysql`](./mugsun-boot-core/src/main/resources/db/migration-mysql/README.md) | `-Pmysql` | No | No |
| Dameng DM8 | [`db/migration-dm`](./mugsun-boot-core/src/main/resources/db/migration-dm/README.md) | `-Pdameng` | No | No |
| openGauss 5.1 / 6.0 | [`db/migration-og`](./mugsun-boot-core/src/main/resources/db/migration-og/README.md) | Flyway off, manual `gsql` | No | No |
| Oracle 23c (19c+) | [`db/migration-oracle`](./mugsun-boot-core/src/main/resources/db/migration-oracle/README.md) | `-Poracle` | No | No |
| SQL Server 2022 | [`db/migration-sqlserver`](./mugsun-boot-core/src/main/resources/db/migration-sqlserver/README.md) | `-Psqlserver` | No | No |

- **Native GIS** requires PostgreSQL with PostGIS. The openGauss, MySQL, Dameng,
  Oracle and SQL Server scripts omit `gis_feature`. Spatial queries can run in Java.
  V20 updates `gis_layer` on every dialect.
- **Built-in AI vector search** requires PostgreSQL with pgvector. Install pgvector
  and enable the `vector` extension **before V1**. Without it, V1 creates `ai_kb_vector`
  without `embedding`. Installing the extension later does not add the column.
  The openGauss schema also omits `embedding`.
- **openGauss** requires `spring.flyway.enabled=false`. Create the database with
  `DBCOMPATIBILITY 'PG'` and run the scripts manually with `gsql`.
  See the [deployment guide](./docs/信创国产库适配指南.md) (Chinese).

### Primary database migration order

For a new database, run the SQL files from one directory in this order
**V1 → V18 → V19 → V20 → V21**. Check each result before continuing. For upgrades,
apply only pending versions. Let Flyway run the migrations where it is enabled.

**PostgreSQL only** — Between V1 and V18, check the Java migration
[`V17__gis_feature_wrap_index`](./mugsun-boot-core/src/main/java/db/migration/V17__gis_feature_wrap_index.java).
If both PostGIS and `gis_feature` are present, perform the equivalent index operations
outside a transaction (`CONCURRENTLY`). Otherwise skip V17.

1. `V1__baseline.sql`
2. `V18__dba_perf_indexes.sql`
3. `V19__tenant_audit_chain.sql`
4. `V20__gis_feature_digest.sql`
5. `V21__phase4_security_ai_hardening.sql`

Before enabling writes, check `gis_layer.feature_digest` (V20),
`sys_user.session_epoch` and `ai_bill.request_id` (V21). Never edit released
migrations. CI verifies their checksums against `db/RELEASED-0.2.sha256`.

### Separate analytics database

Set `TRACK_JDBC_URL` to a dedicated PostgreSQL database named `mugsun_track`.
Only PostgreSQL supports analytics writes. The MySQL scripts are for schema
comparison only. Do not reuse the primary database. Set `mugsun.track.enabled=false`
to disable analytics.

For manual setup, run the
[analytics migrations](./mugsun-boot-track/src/main/resources/db/track/migration/)
in **T1 → T4 → T5 → T6 → T7** order. T4 is a Java migration. Run the equivalent
concurrent index operations outside a transaction. Verify the T6 replay block table,
both 512-character storage keys and the T7 application-scoped indexes.

---

## Security & Engineering Guardrails

| Pillar | Implementation |
| --- | --- |
| **SM2 / SM3 / SM4 Cryptography** | **SM2** password transport encryption on sign-in/reset (unified failure response prevents format oracles); **SM4-GCM** authenticated encryption for sensitive columns, credentials, and API payloads; **SM3** digest and blind indexing. |
| **Password & MFA Hardening** | Concurrency-bounded **Argon2id** (`KdfBoundedPasswordEncoder`) with transparent BCrypt migration; TOTP 2FA with 10 Argon2id-hashed one-time recovery codes; [behavioral captcha](https://mugsun.com/en/pc/captcha) and `PlaintextPasswordTlsGate`. |
| **Tamper-Evident Audit Chain** | Every `sys_oper_log` row chains `SM3(canonical ‖ prev_hash)` and carries an **SM2** signature; one-click chain verification pinpoints the exact first tampered record. MLPS 2.0 Level 3 mapping in [docs/security](./docs/security/等保2.0三级条款映射.md) (ZH). |
| **Architecture & Enforcer Guards** | 12 architectural guard tests (`com.mugsun.boot.arch`) enforce tenant isolation, production-parity Jackson 3 tests, module toggles, and repo cleanliness; Maven Enforcer bans Jackson 2 bridges, `io.modelcontextprotocol*`, and non-whitelisted Spring AI packages (only 4 core libraries allowed). |
| **3-Stage OIDC Quality Gate** | [quality-gate.yml](./.github/workflows/quality-gate.yml): **Stage 1** runs full tests, JaCoCo, SpotBugs + FindSecBugs, **jqwik** property tests, and **PITest 100% mutation coverage** on 12 core security classes; **Stage 2** evaluates from trusted `main` rules with Trivy (vuln/secret/misconfig), CycloneDX SBOM, and Semgrep SAST; **Stage 3** issues **Sigstore OIDC** build provenance attestations on `main`; [ci.yml](./.github/workflows/ci.yml) and [repo-checks.yml](./.github/workflows/repo-checks.yml) run full-history Gitleaks secret scanning and workflow lint. |
| **10M-Row Benchmarks** | Full latency, throughput, and soak-stability benchmarks are published at [Benchmarks](https://mugsun.com/en/guide/benchmark). |

---

## Operational Notes

- Current stable release is **`v2.0.0`**. Review [CHANGELOG.md](./CHANGELOG.md) and the [Upgrade Guide](https://mugsun.com/en/boot/upgrade) before upgrading.
- For public read-only demo hosting, use the turnkey [`deploy/demo/`](./deploy/demo/README.md) kit (zero-build GHCR images, Caddy Auto-HTTPS, dual-layer read-only guards, and scheduled resets); for local evaluation, run the 3-command Docker Compose stack above.
- Scheduled jobs require an external PowerJob Server with `POWERJOB_ENABLED=true` (not bundled in the default Compose files).

---

## Mugsun Ecosystem

| Repository | Version | Role |
| --- | --- | --- |
| **[mugsun-boot](https://github.com/mugsun/mugsun-boot)** | **`v2.0.0`** | **Modular Spring Boot 4 + JDK 25 backend (RBAC, multi-tenancy, workflow, analytics, GIS, AI, 6 SQL dialects)** |
| [mugsun-pc](https://github.com/mugsun/mugsun-pc) | `v2.0.0` | Vue 3.5 + Vite 7 + Element Plus admin console with dynamic permissions and light/dark themes |
| [mugsun-core](https://github.com/mugsun/mugsun-core) | `v2.0.0` | Maven Central foundation (JDK 25 BOM + zero-Spring core tool + 17 Spring Boot 4 starters) |
| [mugsun-track](https://github.com/mugsun/mugsun-track) | `v1.0.0` | Self-hosted browser analytics SDK (`@mugsun/track-web`: events, Web Vitals, errors & replay) |
| [mugsun-uniappx-ui](https://github.com/mugsun/mugsun-uniappx-ui) | `v1.1.1` | Native uni-app x Vapor UI library for 5 platforms (151 components + 9 scene templates) |
| [mugsun-docs](https://github.com/mugsun/mugsun-docs) | `v2.0.0` | Bilingual documentation site [mugsun.com](https://mugsun.com/en/) & `llms.txt` source |
| [mugsun-skills](https://github.com/mugsun/mugsun-skills) | `v2.0.0` | 19 Agent Skills + unified MCP & hooks for AI coding workflows (planning, design, SQL migrations, Vapor UI, TDD, patrol & review) |

---

> ⭐ **100% MIT open source — no paywalls, no encrypted bundles.** If Mugsun saves your team engineering time, give the repository a **Star** or open an [Issue](https://github.com/mugsun/mugsun-boot/issues) with feedback and feature requests.

## Contributing & License

- Please read the [Contributing Guide](https://github.com/mugsun/.github/blob/main/CONTRIBUTING_EN.md) before opening a PR. For schema changes, follow the [Migration Notes](./mugsun-boot-core/src/main/resources/db/migration/README.md) (ZH): released baselines are immutable; add versioned migrations across all 6 dialects.
- Report security vulnerabilities privately via [SECURITY.md](https://github.com/mugsun/.github/blob/main/SECURITY.md); please do not open public issues.
- Released under the [MIT License](./LICENSE). Third-party notices are in [NOTICE](./NOTICE).
