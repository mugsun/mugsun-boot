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
count=0
while read -r sum path || [[ -n "$sum" ]]; do
  [[ -z "${sum}" || "${sum}" == \#* ]] && continue
  if [[ ! "$sum" =~ ^[0-9a-f]{64}$ || ! "$path" =~ ^(mugsun-boot-(core|track)/src/main/resources/)?db/(track/)?migration(-[a-z]+)?/[VT][0-9]+__[a-z0-9_]+\.sql$ ]]; then
    echo "::error file=$MANIFEST::无效的迁移清单条目"; fail=1; continue
  fi
  count=$((count + 1))
  if [[ ! -f "${path}" ]]; then echo "::error file=${path}::已发布迁移被删除或改名：${path}"; fail=1; continue; fi
  actual=$(sha256_line "${path}" | awk '{print $1}')
  if [[ "${actual}" != "${sum}" ]]; then
    echo "::error file=${path}::已发布迁移被修改：${path}（期望 ${sum}，实际 ${actual}）。请恢复原文件，改动写进新的 Vn__*.sql。"; fail=1
  fi
done < "${MANIFEST}"
if [[ $count -eq 0 ]]; then
  echo "::error file=$MANIFEST::已发布迁移清单为空"; fail=1
fi
# 首次补登记或声明了发布标签时回溯发布标签核对完整性；独立测试仓未声明标签且未传 RELEASE_TAG 时跳过标签查找。
has_base_entries=0
if git cat-file -e "$BASE_SHA:$MANIFEST" 2>/dev/null; then
  has_base_entries=$(git show "$BASE_SHA:$MANIFEST" | awk '$1 !~ /^#/ && NF == 2 {n++} END {print n+0}')
fi
release="${RELEASE_TAG:-}"
if [[ -z "$release" ]]; then
  tag_decl=$(awk '/^#[[:space:]]*release-tag:[[:space:]]*/ {sub(/^#[[:space:]]*release-tag:[[:space:]]*/, ""); gsub(/[[:space:]]+$/, ""); print; exit}' "$MANIFEST")
  [[ -n "$tag_decl" ]] && release="$tag_decl"
fi
if [[ -n "$release" ]]; then
  if [[ "$release" != refs/* ]]; then
    release="refs/tags/$release"
  fi
  if git cat-file -e "$release^{tree}" 2>/dev/null; then
    released=$(git ls-tree -r --name-only "$release" -- \
      db mugsun-boot-core/src/main/resources/db mugsun-boot-track/src/main/resources/db/track \
      | grep -E '(^|/)migration(-[a-z]+)?/[VT][0-9]+__[a-z0-9_]+\.sql$' || true)
    while read -r file; do
      [[ -z "$file" ]] && continue
      if ! awk -v file="$file" '$1 !~ /^#/ && $2 == file {found=1} END {exit !found}' "$MANIFEST"; then
        echo "::error file=$MANIFEST::漏登已发布迁移：$file"; fail=1
      elif ! git diff --quiet "$release" -- "$file"; then
        echo "::error file=$file::已发布迁移与 ${release} 不一致"; fail=1
      fi
    done <<< "$released"
  elif [[ "$has_base_entries" -eq 0 || "${CI:-}" == "true" ]]; then
    echo "::error::首次登记或 CI 校验缺少可信发布标签 ${release}，请获取完整发布历史"
    exit 1
  fi
fi
[[ $fail -eq 0 ]] && echo "released migrations OK ($count files)"
exit $fail
