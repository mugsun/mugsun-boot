#!/usr/bin/env bash
# Mugsun 公开只读演示站一键幂等部署脚本（支持生产 Auto-HTTPS 与本地 HTTP 冒烟模式）
# 兼容 macOS bash 3.2 与 Linux bash 4/5；零 Maven/Node 编译（直接拉取 GHCR 1.1.0 预构建镜像）。
#
# 用法示例：
#   ./deploy/demo/deploy-demo.sh --domain demo.mugsun.com
#   ./deploy/demo/deploy-demo.sh --local --http-port 18088 --https-port 18443 --project mugsun-demo-e2e --net-prefix 172.30.98
set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
REPO_ROOT="${MUGSUN_BOOT_DIR:-$(cd "${SCRIPT_DIR}/../.." && pwd)}"
PROD_COMPOSE="${DEMO_PROD_COMPOSE:-${SCRIPT_DIR}/docker-compose.prod.yml}"
CADDYFILE_PATH="${DEMO_CADDYFILE:-${SCRIPT_DIR}/Caddyfile}"

DOMAIN="demo.mugsun.com"
LOCAL_MODE=0
ENV_FILE="${HOME}/.mugsun-demo.env"
PROJECT="mugsun-demo"
HTTP_PORT=""
HTTPS_PORT=""
PC_LOCAL_PORT=""
NET_PREFIX=""
NO_PULL=0
TIMEOUT=300
DOMAIN_SET=0
HTTP_PORT_SET=0
HTTPS_PORT_SET=0
PC_LOCAL_PORT_SET=0
NET_PREFIX_SET=0

usage() {
  cat <<'EOF'
Usage: deploy-demo.sh [options]

Options:
  --domain <host>         Public HTTPS domain for Caddy Auto-HTTPS (default: demo.mugsun.com)
  --local                 Local HTTP test mode (DEMO_SITE_ADDRESS=:80, binds 127.0.0.1)
  --env-file <path>       Secrets & runtime env file outside repo (default: ~/.mugsun-demo.env)
  --project <name>        Docker Compose project name (default: mugsun-demo)
  --http-port <port>      Host HTTP port for Caddy (default: 80, or 18088 with --local)
  --https-port <port>     Host HTTPS port for Caddy (default: 443, or 18443 with --local)
  --pc-local-port <port>  Loopback-only port for mugsun-pc Nginx (default: 8088, or 18089 with --local)
  --net-prefix <a.b.c>    Compose /24 subnet prefix (default: 172.30.88)
  --no-pull               Skip pulling remote images (use locally cached images)
  --timeout <seconds>     Health check wait timeout in seconds (default: 300)
  -h, --help              Show this help
EOF
}

die() {
  printf 'ERROR: %s\n' "$*" >&2
  exit 1
}

info() {
  printf '>> %s\n' "$*"
}

while [ $# -gt 0 ]; do
  case "$1" in
    --domain)
      [ $# -ge 2 ] || die "--domain requires a value"
      DOMAIN="$2"
      DOMAIN_SET=1
      shift 2
      ;;
    --local)
      LOCAL_MODE=1
      shift
      ;;
    --env-file)
      [ $# -ge 2 ] || die "--env-file requires a value"
      ENV_FILE="$2"
      shift 2
      ;;
    --project)
      [ $# -ge 2 ] || die "--project requires a value"
      PROJECT="$2"
      shift 2
      ;;
    --http-port)
      [ $# -ge 2 ] || die "--http-port requires a value"
      HTTP_PORT="$2"
      HTTP_PORT_SET=1
      shift 2
      ;;
    --https-port)
      [ $# -ge 2 ] || die "--https-port requires a value"
      HTTPS_PORT="$2"
      HTTPS_PORT_SET=1
      shift 2
      ;;
    --pc-local-port)
      [ $# -ge 2 ] || die "--pc-local-port requires a value"
      PC_LOCAL_PORT="$2"
      PC_LOCAL_PORT_SET=1
      shift 2
      ;;
    --net-prefix)
      [ $# -ge 2 ] || die "--net-prefix requires a value"
      NET_PREFIX="$2"
      NET_PREFIX_SET=1
      shift 2
      ;;
    --no-pull)
      NO_PULL=1
      shift
      ;;
    --timeout)
      [ $# -ge 2 ] || die "--timeout requires a value"
      TIMEOUT="$2"
      shift 2
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      die "Unknown option: $1 (use --help)"
      ;;
  esac
done

# Validate inputs
if [ "$LOCAL_MODE" -eq 0 ]; then
  printf '%s' "$DOMAIN" | grep -Eq '^[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?(\.[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?)+$' \
    || die "Invalid domain name: ${DOMAIN}"
fi
printf '%s' "$PROJECT" | grep -Eq '^[a-z0-9][a-z0-9_-]*$' \
  || die "Invalid project name: ${PROJECT}"
printf '%s' "$TIMEOUT" | grep -Eq '^[0-9]+$' \
  || die "Invalid timeout: ${TIMEOUT}"

# Pre-flight dependency checks
command -v docker >/dev/null 2>&1 || die "docker is required"
docker compose version >/dev/null 2>&1 || die "docker compose v2 plugin is required"
docker info >/dev/null 2>&1 || die "docker daemon is not reachable"
command -v openssl >/dev/null 2>&1 || die "openssl is required"
command -v curl >/dev/null 2>&1 || die "curl is required"

[ -f "${REPO_ROOT}/docker-compose.full.yml" ] || die "Missing ${REPO_ROOT}/docker-compose.full.yml"
[ -f "${REPO_ROOT}/docker-compose.demo.yml" ] || die "Missing ${REPO_ROOT}/docker-compose.demo.yml"
[ -f "${REPO_ROOT}/docs/demo/sql/demo-accounts.sql" ] || die "Missing ${REPO_ROOT}/docs/demo/sql/demo-accounts.sql"
[ -f "${PROD_COMPOSE}" ] || die "Missing ${PROD_COMPOSE}"
[ -f "${CADDYFILE_PATH}" ] || die "Missing ${CADDYFILE_PATH}"

# Read existing env file safely (key=value lines only, no arbitrary shell execution)
read_env_val() {
  key="$1"
  file="$2"
  [ -f "$file" ] || return 0
  sed -n "s/^${key}=//p" "$file" | tail -n 1
}

EXISTING_RO=$(read_env_val MUGSUN_DEMO_RO_DB_PASSWORD "$ENV_FILE")
EXISTING_LOG=$(read_env_val MUGSUN_DEMO_LOG_DB_PASSWORD "$ENV_FILE")
EXISTING_TRK=$(read_env_val MUGSUN_DEMO_TRACK_DB_PASSWORD "$ENV_FILE")

if [ "$DOMAIN_SET" -eq 0 ] && [ "$LOCAL_MODE" -eq 0 ]; then
  existing_domain=$(read_env_val DEMO_DOMAIN "$ENV_FILE")
  [ -n "$existing_domain" ] && DOMAIN="$existing_domain"
fi

if [ "$HTTP_PORT_SET" -eq 0 ]; then
  existing_http=$(read_env_val DEMO_HTTP_PORT "$ENV_FILE")
  if [ -n "$existing_http" ]; then
    HTTP_PORT="$existing_http"
  elif [ "$LOCAL_MODE" -eq 1 ]; then
    HTTP_PORT="18088"
  else
    HTTP_PORT="80"
  fi
fi

if [ "$HTTPS_PORT_SET" -eq 0 ]; then
  existing_https=$(read_env_val DEMO_HTTPS_PORT "$ENV_FILE")
  if [ -n "$existing_https" ]; then
    HTTPS_PORT="$existing_https"
  elif [ "$LOCAL_MODE" -eq 1 ]; then
    HTTPS_PORT="18443"
  else
    HTTPS_PORT="443"
  fi
fi

if [ "$PC_LOCAL_PORT_SET" -eq 0 ]; then
  existing_pc=$(read_env_val MUGSUN_HTTP_PORT "$ENV_FILE")
  if [ -n "$existing_pc" ]; then
    PC_LOCAL_PORT="$existing_pc"
  elif [ "$LOCAL_MODE" -eq 1 ]; then
    PC_LOCAL_PORT="18089"
  else
    PC_LOCAL_PORT="8088"
  fi
fi

if [ "$NET_PREFIX_SET" -eq 0 ]; then
  existing_net=$(read_env_val MUGSUN_NET_PREFIX "$ENV_FILE")
  if [ -n "$existing_net" ]; then
    NET_PREFIX="$existing_net"
  else
    NET_PREFIX="172.30.88"
  fi
fi

for p in "$HTTP_PORT" "$HTTPS_PORT" "$PC_LOCAL_PORT"; do
  printf '%s' "$p" | grep -Eq '^[0-9]+$' || die "Invalid port number: ${p}"
  [ "$p" -ge 1 ] && [ "$p" -le 65535 ] || die "Port out of range (1-65535): ${p}"
done
printf '%s' "$NET_PREFIX" | grep -Eq '^([0-9]{1,3}\.){2}[0-9]{1,3}$' \
  || die "Invalid net prefix (expected a.b.c): ${NET_PREFIX}"

if [ "$LOCAL_MODE" -eq 1 ]; then
  HTTP_BIND="127.0.0.1"
  HTTPS_BIND="127.0.0.1"
  SITE_ADDRESS=":80"
  FRONT_URL="http://127.0.0.1:${HTTP_PORT}"
else
  HTTP_BIND="0.0.0.0"
  HTTPS_BIND="0.0.0.0"
  SITE_ADDRESS="${DOMAIN}"
  FRONT_URL="https://${DOMAIN}"
fi

# Check whether target host ports are already used by another process outside this compose project
port_in_use_by_other() {
  port="$1"
  svc="$2"
  # Allow if our own project's service already owns this port (idempotent re-run)
  own_port=$(docker compose -p "$PROJECT" ps --format '{{.Ports}}' "$svc" 2>/dev/null || true)
  case "$own_port" in
    *":${port}->"* ) return 1 ;;
  esac
  if command -v ss >/dev/null 2>&1; then
    ss -H -ltn "sport = :${port}" 2>/dev/null | grep -q . && return 0
  elif command -v lsof >/dev/null 2>&1; then
    lsof -iTCP:"${port}" -sTCP:LISTEN >/dev/null 2>&1 && return 0
  fi
  return 1
}

if port_in_use_by_other "$HTTP_PORT" "caddy"; then
  die "Host port ${HTTP_PORT} is already in use by another process (use --http-port to override)"
fi
if [ "$LOCAL_MODE" -eq 0 ] && port_in_use_by_other "$HTTPS_PORT" "caddy"; then
  die "Host port ${HTTPS_PORT} is already in use by another process (use --https-port to override)"
fi
if port_in_use_by_other "$PC_LOCAL_PORT" "pc"; then
  die "Host loopback port ${PC_LOCAL_PORT} is already in use by another process (use --pc-local-port to override)"
fi

# Generate strong alphanumeric demo DB passwords (>=16 chars, matching demo-accounts validation)
gen_pw() {
  val=$(openssl rand -hex 16)
  [ "${#val}" -eq 32 ] || die "openssl failed to generate 32-char password"
  printf '%s' "$val"
}

valid_pw() {
  printf '%s' "$1" | grep -Eq '^[A-Za-z0-9]{16,}$'
}

RO_PW="$EXISTING_RO"
LOG_PW="$EXISTING_LOG"
TRK_PW="$EXISTING_TRK"
if ! valid_pw "$RO_PW"; then RO_PW=$(gen_pw); fi
if ! valid_pw "$LOG_PW"; then LOG_PW=$(gen_pw); fi
if ! valid_pw "$TRK_PW"; then TRK_PW=$(gen_pw); fi

# Write env file atomically with 0600 permissions
ENV_DIR=$(dirname "$ENV_FILE")
mkdir -p "$ENV_DIR"
umask 077
ENV_TMP="${ENV_FILE}.tmp.$$"
cat >"$ENV_TMP" <<EOF
# Generated by deploy/demo/deploy-demo.sh (mode 0600; keep outside git)
DEMO_PROJECT_NAME=${PROJECT}
DEMO_DOMAIN=${DOMAIN}
DEMO_SITE_ADDRESS=${SITE_ADDRESS}
MUGSUN_DEMO_FRONT_URL=${FRONT_URL}
MUGSUN_DEMO_WS_ALLOWED_ORIGINS=${FRONT_URL}
DEMO_HTTP_BIND=${HTTP_BIND}
DEMO_HTTPS_BIND=${HTTPS_BIND}
DEMO_HTTP_PORT=${HTTP_PORT}
DEMO_HTTPS_PORT=${HTTPS_PORT}
MUGSUN_HTTP_PORT=${PC_LOCAL_PORT}
MUGSUN_NET_PREFIX=${NET_PREFIX}
DEMO_CADDYFILE=${CADDYFILE_PATH}
MUGSUN_DEMO_REDIS_DB=4
MUGSUN_DEMO_RO_DB_PASSWORD=${RO_PW}
MUGSUN_DEMO_LOG_DB_PASSWORD=${LOG_PW}
MUGSUN_DEMO_TRACK_DB_PASSWORD=${TRK_PW}
EOF
chmod 600 "$ENV_TMP"
mv "$ENV_TMP" "$ENV_FILE"
info "Environment config ready at ${ENV_FILE} (mode 0600)"

DC=(
  docker compose
  --project-directory "$REPO_ROOT"
  -p "$PROJECT"
  --env-file "$ENV_FILE"
  -f "${REPO_ROOT}/docker-compose.full.yml"
  -f "${REPO_ROOT}/docker-compose.demo.yml"
  -f "${PROD_COMPOSE}"
)

# Pull prebuilt images (zero Maven / Node compilation on VPS)
if [ "$NO_PULL" -eq 0 ]; then
  info "Pulling prebuilt GHCR & Docker Hub images (postgres, redis, boot, pc, caddy)..."
  "${DC[@]}" pull postgres redis boot pc caddy
fi

# Build tiny alpine init helper only if absent (~5s, no Maven/Node)
if ! docker image inspect mugsun-full-init:local >/dev/null 2>&1; then
  info "Building lightweight alpine secret-init helper (mugsun-full-init:local)..."
  "${DC[@]}" build init
fi

info "Starting Mugsun read-only demo stack (project: ${PROJECT})..."
"${DC[@]}" up -d postgres redis boot pc caddy

# Wait for boot and caddy to become healthy and serve HTTP 200
info "Waiting up to ${TIMEOUT}s for /actuator/health UP and frontend HTTP 200..."
START_TS=$(date +%s)
HEALTH_URL="http://127.0.0.1:${PC_LOCAL_PORT}/api/actuator/health"
FRONT_CHECK_URL="http://127.0.0.1:${PC_LOCAL_PORT}/"
if [ "$LOCAL_MODE" -eq 1 ]; then
  HEALTH_URL="http://127.0.0.1:${HTTP_PORT}/api/actuator/health"
  FRONT_CHECK_URL="http://127.0.0.1:${HTTP_PORT}/"
fi

READY=0
while true; do
  NOW_TS=$(date +%s)
  ELAPSED=$((NOW_TS - START_TS))
  if [ "$ELAPSED" -ge "$TIMEOUT" ]; then
    break
  fi
  boot_cid=$("${DC[@]}" ps -q boot 2>/dev/null || true)
  caddy_cid=$("${DC[@]}" ps -q caddy 2>/dev/null || true)
  boot_health=""
  caddy_health=""
  [ -n "$boot_cid" ] && boot_health=$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{end}}' "$boot_cid" 2>/dev/null || true)
  [ -n "$caddy_cid" ] && caddy_health=$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{end}}' "$caddy_cid" 2>/dev/null || true)

  if [ "$boot_health" = "healthy" ] && [ "$caddy_health" = "healthy" ]; then
    health_body=$(curl -fsS -m 5 "$HEALTH_URL" 2>/dev/null || true)
    front_code=$(curl -s -m 5 -o /dev/null -w '%{http_code}' "$FRONT_CHECK_URL" 2>/dev/null || true)
    case "$health_body" in
      *'"status":"UP"'*)
        if [ "$front_code" = "200" ]; then
          READY=1
          break
        fi
        ;;
    esac
  fi
  sleep 3
done

if [ "$READY" -ne 1 ]; then
  printf 'ERROR: Demo stack did not become healthy within %ss\n' "$TIMEOUT" >&2
  "${DC[@]}" ps -a >&2 || true
  "${DC[@]}" logs --tail 60 boot caddy >&2 || true
  exit 1
fi

HTTPS_NOTE=""
if [ "$LOCAL_MODE" -eq 0 ]; then
  https_body=$(curl -fsS -m 8 "https://${DOMAIN}/api/actuator/health" 2>/dev/null || true)
  case "$https_body" in
    *'"status":"UP"'*)
      HTTPS_NOTE="Verified live HTTPS certificate & health at https://${DOMAIN}/api/actuator/health"
      ;;
    *)
      HTTPS_NOTE="Local stack is UP; ensure DNS A record for ${DOMAIN} points to this host so Caddy completes ACME TLS."
      ;;
  esac
fi

ADMIN_LINE=$("${DC[@]}" run --rm -T init show 2>/dev/null | head -n 1 || true)
ELAPSED=$(($(date +%s) - START_TS))

printf '\n'
printf '============================================================\n'
printf ' Mugsun Read-Only Demo Ready (%ss)\n' "$ELAPSED"
printf '   URL:          %s\n' "$FRONT_URL"
printf '   Health:       %s/api/actuator/health\n' "$FRONT_URL"
printf '   Username:     admin\n'
if [ -n "$ADMIN_LINE" ]; then
  printf '   Credential:   %s\n' "$ADMIN_LINE"
else
  printf '   Credential:   run init show (see command below)\n'
fi
printf '   Protection:   prod,demo (HTTP 403 DEMO_READONLY + PG SELECT-only)\n'
if [ -n "$HTTPS_NOTE" ]; then
  printf '   TLS Status:   %s\n' "$HTTPS_NOTE"
fi
printf '   Env File:     %s (mode 0600, keep out of git)\n' "$ENV_FILE"
printf '   Reset Cmd:    %s/reset-demo.sh --env-file %s --project %s\n' "$SCRIPT_DIR" "$ENV_FILE" "$PROJECT"
printf '   Show Pwd Cmd: docker compose -p %s --env-file %s -f %s/docker-compose.full.yml -f %s/docker-compose.demo.yml -f %s run --rm -T init show\n' \
  "$PROJECT" "$ENV_FILE" "$REPO_ROOT" "$REPO_ROOT" "$PROD_COMPOSE"
printf '============================================================\n'
