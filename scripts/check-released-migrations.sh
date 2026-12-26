#!/usr/bin/env bash
# 已发布的 Flyway 迁移不可修改：逐个比对发布清单中登记的文件哈希。
# 只允许新增 Vn__*.sql；发版时把新迁移追加进清单（scripts/check-released-migrations.sh --print 生成行）。
set -euo pipefail
cd "$(dirname "$0")/.."
MANIFEST=db/RELEASED-0.2.sha256
sha256_line() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1"
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1"
  else
    python3 -c 'import hashlib,sys; print(hashlib.sha256(open(sys.argv[1],"rb").read()).hexdigest()+"  "+sys.argv[1])' "$1"
  fi
}
if [[ "${1:-}" == "--print" ]]; then
  shift; for f in "$@"; do sha256_line "$f"; done; exit 0
fi
fail=0
# 清单本身只能追加：与基线比，有删改行即失败。BASE_SHA 可由环境变量或首个位置参数传入
# （CI 通过 scripts/ci/resolve-migration-base.sh 求出）；为空或不可达一律失败，不跳过
BASE_SHA="${BASE_SHA:-${1:-}}"
if [[ -z "${BASE_SHA}" ]]; then
  echo "::error::BASE_SHA 为空，无法比对已发布清单"; exit 1
fi
if ! git cat-file -e "${BASE_SHA}^{tree}" 2>/dev/null; then
  echo "::error::BASE_SHA ${BASE_SHA} 在仓库里不可达"; exit 1
fi
removed=$(git diff "$BASE_SHA" -- "${MANIFEST}" | grep -E '^-[^-]' || true)
if [[ -n "$removed" ]]; then echo "::error file=${MANIFEST}::已发布清单只能追加，不能删改："; echo "$removed"; fail=1; fi
while read -r sum path; do
  [[ -z "${sum}" || "${sum}" == \#* ]] && continue
  if [[ ! -f "${path}" ]]; then echo "::error file=${path}::已发布迁移被删除或改名：${path}"; fail=1; continue; fi
  actual=$(sha256_line "${path}" | awk '{print $1}')
  if [[ "${actual}" != "${sum}" ]]; then
    echo "::error file=${path}::已发布迁移被修改：${path}（期望 ${sum}，实际 ${actual}）。请恢复原文件，改动写进新的 Vn__*.sql。"; fail=1
  fi
done < "${MANIFEST}"
[[ $fail -eq 0 ]] && echo "released migrations OK ($(grep -cv '^#' "${MANIFEST}") files)"
exit $fail
