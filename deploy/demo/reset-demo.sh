#!/usr/bin/env bash
# Mugsun 演示站幂等重置脚本（PostgreSQL + Redis DB 4），供手工执行或 systemd timer / cron 定时调用。
# 兼容 macOS bash 3.2 与 Linux bash 4/5；不依赖宿主机 docker.sock 挂载，不重建镜像，不丢失 TLS 证书与密钥卷。
#
# 模式：
#   --full (默认): 停 boot -> 重建 mugsun / mugsun_track 并装 postgis+vector -> 重跑 boot-migrate/demo-accounts/demo-prepare
#                  -> FLUSHDB demo Redis -> 启动 boot 并校验 /api/actuator/health UP 与首页 HTTP 200。
#   --soft:        零停机清理 demo 日志表与 demo Redis DB（不中断访客连接）。
set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
REPO_ROOT="${MUGSUN_BOOT_DIR:-$(cd "${SCRIPT_DIR}/../.." && pwd)}"
PROD_COMPOSE="${DEMO_PROD_COMPOSE:-${SCRIPT_DIR}/docker-compose.prod.yml}"

ENV_FILE="${HOME}/.mugsun-demo.env"
PROJECT=""
MODE="full"
TIMEOUT=240

usage() {
  cat <<'EOF'
Usage: reset-demo.sh [options]

Options:
  --env-file <path>   Demo env file created by deploy-demo.sh (default: ~/.mugsun-demo.env)
  --project <name>    Docker Compose project name (default: DEMO_PROJECT_NAME from env-file, else mugsun-demo)
  --full              Full clean-slate DB recreate + boot-migrate + demo-accounts + Redis flush (default)
  --soft              Zero-downtime flush of demo Redis DB and demo log tables only
  --timeout <seconds> Health wait timeout after reset (default: 240)
  -h, --help          Show this help
EOF
}

die() {
  printf 'ERROR: %s\n' "$*" >&2
  exit 1
}

info() {
  printf '[%s] %s\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$*"
}

while [ $# -gt 0 ]; do
  case "$1" in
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
    --full)
      MODE="full"
      shift
      ;;
    --soft)
      MODE="soft"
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

[ -f "$ENV_FILE" ] || die "Env file not found: ${ENV_FILE} (run deploy-demo.sh first)"
[ -f "${REPO_ROOT}/docker-compose.full.yml" ] || die "Missing ${REPO_ROOT}/docker-compose.full.yml"
[ -f "${REPO_ROOT}/docker-compose.demo.yml" ] || die "Missing ${REPO_ROOT}/docker-compose.demo.yml"
[ -f "${PROD_COMPOSE}" ] || die "Missing ${PROD_COMPOSE}"
command -v docker >/dev/null 2>&1 || die "docker is required"
command -v curl >/dev/null 2>&1 || die "curl is required"

read_env_val() {
  key="$1"
  sed -n "s/^${key}=//p" "$ENV_FILE" | tail -n 1
}

if [ -z "$PROJECT" ]; then
  PROJECT=$(read_env_val DEMO_PROJECT_NAME)
  [ -n "$PROJECT" ] || PROJECT="mugsun-demo"
fi
printf '%s' "$PROJECT" | grep -Eq '^[a-z0-9][a-z0-9_-]*$' || die "Invalid project name: ${PROJECT}"

REDIS_DB=$(read_env_val MUGSUN_DEMO_REDIS_DB)
[ -n "$REDIS_DB" ] || REDIS_DB="4"
printf '%s' "$REDIS_DB" | grep -Eq '^[0-9]+$' || die "Invalid MUGSUN_DEMO_REDIS_DB: ${REDIS_DB}"

SITE_ADDRESS=$(read_env_val DEMO_SITE_ADDRESS)
HTTP_PORT=$(read_env_val DEMO_HTTP_PORT)
[ -n "$HTTP_PORT" ] || HTTP_PORT="80"
PC_LOCAL_PORT=$(read_env_val MUGSUN_HTTP_PORT)
[ -n "$PC_LOCAL_PORT" ] || PC_LOCAL_PORT="8088"

# Portable lock directory so overlapping cron/systemd triggers never race
LOCK_DIR="/tmp/mugsun-demo-reset-${PROJECT}.lock"
if ! mkdir "$LOCK_DIR" 2>/dev/null; then
  die "Another reset is already running for project ${PROJECT} (${LOCK_DIR})"
fi
cleanup_lock() {
  rmdir "$LOCK_DIR" >/dev/null 2>&1 || true
}
trap cleanup_lock EXIT

DC=(
  docker compose
  --project-directory "$REPO_ROOT"
  -p "$PROJECT"
  --env-file "$ENV_FILE"
  -f "${REPO_ROOT}/docker-compose.full.yml"
  -f "${REPO_ROOT}/docker-compose.demo.yml"
  -f "${PROD_COMPOSE}"
)

# Verify core stateful services exist and are running
pg_cid=$("${DC[@]}" ps -q postgres 2>/dev/null || true)
redis_cid=$("${DC[@]}" ps -q redis 2>/dev/null || true)
[ -n "$pg_cid" ] || die "postgres container not found in project ${PROJECT}"
[ -n "$redis_cid" ] || die "redis container not found in project ${PROJECT}"

flush_demo_redis() {
  info "Flushing demo Redis DB ${REDIS_DB}..."
  "${DC[@]}" exec -T redis sh -c \
    'REDISCLI_AUTH="$(sed -n "s/^requirepass //p" /secrets/redis.conf)" redis-cli -n "'"${REDIS_DB}"'" FLUSHDB' >/dev/null
}

wait_healthy() {
  if [ "$SITE_ADDRESS" = ":80" ]; then
    health_url="http://127.0.0.1:${HTTP_PORT}/api/actuator/health"
    front_url="http://127.0.0.1:${HTTP_PORT}/"
  else
    health_url="http://127.0.0.1:${PC_LOCAL_PORT}/api/actuator/health"
    front_url="http://127.0.0.1:${PC_LOCAL_PORT}/"
  fi
  info "Waiting for boot health UP and frontend HTTP 200 (${health_url})..."
  start_ts=$(date +%s)
  while true; do
    now_ts=$(date +%s)
    if [ $((now_ts - start_ts)) -ge "$TIMEOUT" ]; then
      die "Stack failed to recover healthy within ${TIMEOUT}s after reset"
    fi
    body=$(curl -fsS -m 5 "$health_url" 2>/dev/null || true)
    code=$(curl -s -m 5 -o /dev/null -w '%{http_code}' "$front_url" 2>/dev/null || true)
    case "$body" in
      *'"status":"UP"'*)
        if [ "$code" = "200" ]; then
          info "Health verified: /api/actuator/health=UP, frontend HTTP=${code} ($((now_ts - start_ts))s)"
          return 0
        fi
        ;;
    esac
    sleep 3
  done
}

START_ALL=$(date +%s)

if [ "$MODE" = "soft" ]; then
  info "Running soft (zero-downtime) demo reset for project ${PROJECT}..."
  "${DC[@]}" exec -T postgres sh -c '
    set -eu
    . /secrets/db.env
    export PGPASSWORD="$MUGSUN_DB_PASSWORD"
    psql -U postgres -d mugsun -v ON_ERROR_STOP=1 -q \
      -c "TRUNCATE TABLE sys_login_log, sys_api_log, sys_error_log, sys_oper_log, sys_usual_log;"
  '
  flush_demo_redis
  wait_healthy
  info "Soft demo reset completed in $(($(date +%s) - START_ALL))s"
  exit 0
fi

info "Running full clean-slate demo reset for project ${PROJECT}..."

# 1. Stop boot so no active connections block DROP DATABASE and max_connections=30 has full headroom
info "Stopping boot gracefully..."
"${DC[@]}" stop boot

# 2. Terminate lingering sessions and drop/recreate mugsun + mugsun_track with PostGIS & pgvector
info "Recreating mugsun and mugsun_track databases..."
"${DC[@]}" exec -T postgres sh -s <<'EOF'
set -eu
. /secrets/db.env
export PGPASSWORD="$MUGSUN_DB_PASSWORD"
psql -U postgres -d postgres -v ON_ERROR_STOP=1 -q \
  -c "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname IN ('mugsun', 'mugsun_track') AND pid <> pg_backend_pid();"
psql -U postgres -d postgres -v ON_ERROR_STOP=1 -q -c "DROP DATABASE IF EXISTS mugsun;"
psql -U postgres -d postgres -v ON_ERROR_STOP=1 -q -c "DROP DATABASE IF EXISTS mugsun_track;"
psql -U postgres -d postgres -v ON_ERROR_STOP=1 -q -c "CREATE DATABASE mugsun OWNER mugsun;"
psql -U postgres -d postgres -v ON_ERROR_STOP=1 -q -c "CREATE DATABASE mugsun_track OWNER mugsun;"
psql -U postgres -d mugsun -v ON_ERROR_STOP=1 -q -c "CREATE EXTENSION IF NOT EXISTS postgis;"
psql -U postgres -d mugsun -v ON_ERROR_STOP=1 -q -c "CREATE EXTENSION IF NOT EXISTS vector;"
EOF

# 3. Re-run owner migrations + baseline seeding
info "Running boot-migrate (Flyway + baseline seed)..."
"${DC[@]}" run --rm --no-deps boot-migrate

# 4. Re-grant least-privilege demo roles and clear must_change_password
info "Running demo-accounts & demo-prepare..."
"${DC[@]}" run --rm --no-deps demo-accounts
"${DC[@]}" run --rm --no-deps demo-prepare

# 5. Flush demo Redis DB 4 before starting boot
flush_demo_redis

# 6. Start boot and wait for full recovery
info "Starting boot..."
"${DC[@]}" up -d --no-deps boot
wait_healthy

info "Full demo reset completed in $(($(date +%s) - START_ALL))s"
