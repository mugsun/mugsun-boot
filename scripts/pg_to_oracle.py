#!/usr/bin/env python3
"""Convert PostgreSQL Flyway scripts to Oracle 23c (19c+/23ai compatible) syntax."""
from __future__ import annotations

import re
from pathlib import Path

_DB = Path(__file__).resolve().parents[1] / "mugsun-boot-core/src/main/resources/db"
SRC = _DB / "migration"
DST = _DB / "migration-oracle"

HEADER = (
    "-- 由 scripts/pg_to_oracle.py 从 db/migration 转换（Oracle 23c / 19c+ 兼容）。\n"
    "-- 不引用 pg_catalog / ON CONFLICT / WHERE 部分索引 / VALUES 行构造器 / LIMIT；\n"
    "-- 软删除唯一约束采用 Oracle 函数唯一索引 CASE WHEN is_deleted = 0 THEN col END。\n\n"
)

MANUAL_MARK = "pg2oracle: manual"

VALUES_RE = re.compile(
    r"FROM\s*\(\s*VALUES\s*(?P<body>.*?)\s*\)\s*AS\s+(?P<alias>\w+)\s*\((?P<cols>[^)]+)\)",
    re.IGNORECASE | re.DOTALL,
)

AI_KB_VECTOR_ORACLE = """-- Oracle 无 pgvector 扩展，按非向量路径补齐 ai_knowledge_asset.content_text 与 ai_kb_vector 元数据表
ALTER TABLE ai_knowledge_asset ADD content_text CLOB;

CREATE TABLE ai_kb_vector (
\tid              NUMBER(19) PRIMARY KEY,
\ttenant_id       VARCHAR2(12),
\tknowledge_id    NUMBER(19) NOT NULL,
\tsegment_id      NUMBER(19) NOT NULL,
\tasset_id        NUMBER(19),
\tdims            NUMBER(10) DEFAULT 768 NOT NULL,
\tcontent_preview VARCHAR2(512),
\tcreate_time     TIMESTAMP,
\tupdate_time     TIMESTAMP,
\tis_deleted      NUMBER(10) DEFAULT 0 NOT NULL
);

CREATE UNIQUE INDEX uk_ai_kb_vector_seg ON ai_kb_vector (CASE WHEN is_deleted = 0 THEN segment_id END);
CREATE INDEX idx_ai_kb_vector_kb ON ai_kb_vector (knowledge_id);
"""

V11_DUP_CHECK_PLACEHOLDER = "-- __ORACLE_V11_DUP_TENANT_CHECK__"

V11_DUP_CHECK_ORACLE = """DECLARE
\tdup_tenant NUMBER(10);
BEGIN
\tSELECT COUNT(*) INTO dup_tenant FROM (
\t\tSELECT tenant_code FROM sys_tenant GROUP BY tenant_code HAVING COUNT(*) > 1) d;
\tIF dup_tenant > 0 THEN
\t\tRAISE_APPLICATION_ERROR(-20001, 'V11 升级中止：sys_tenant 有 ' || dup_tenant
\t\t\t|| ' 个租户编号被重复使用（含已删除行），全量唯一索引建不了。请按 https://docs.mugsun.com/boot/upgrade 的「V11 中止：租户编号被复用」一节查出并处理，再重新执行迁移');
\tEND IF;
END;
/"""


def transform_outside_strings(sql: str, fn) -> str:
    """只对单引号字符串字面量与单行注释之外的 SQL 代码片段执行变换，绝不污染种子字符串。"""
    out: list[str] = []
    buf: list[str] = []
    i = 0
    n = len(sql)
    while i < n:
        ch = sql[i]
        if ch == "'":
            if buf:
                out.append(fn("".join(buf)))
                buf = []
            j = i + 1
            while j < n:
                if sql[j] == "'":
                    if j + 1 < n and sql[j + 1] == "'":
                        j += 2
                        continue
                    j += 1
                    break
                j += 1
            out.append(sql[i:j])
            i = j
        elif ch == "-" and i + 1 < n and sql[i + 1] == "-":
            if buf:
                out.append(fn("".join(buf)))
                buf = []
            j = sql.find("\n", i)
            if j == -1:
                j = n
            out.append(sql[i:j])
            i = j
        else:
            buf.append(ch)
            i += 1
    if buf:
        out.append(fn("".join(buf)))
    return "".join(out)


def split_statements(sql: str) -> list[str]:
    """按字符串与注释外的分号拆分 SQL 语句，保留每段前导注释。"""
    stmts: list[str] = []
    buf: list[str] = []
    i = 0
    n = len(sql)
    while i < n:
        ch = sql[i]
        if ch == "'":
            j = i + 1
            while j < n:
                if sql[j] == "'":
                    if j + 1 < n and sql[j + 1] == "'":
                        j += 2
                        continue
                    j += 1
                    break
                j += 1
            buf.append(sql[i:j])
            i = j
        elif ch == "-" and i + 1 < n and sql[i + 1] == "-":
            j = sql.find("\n", i)
            if j == -1:
                j = n
            buf.append(sql[i:j])
            i = j
        elif ch == ";":
            buf.append(";")
            stmts.append("".join(buf))
            buf = []
            i += 1
        else:
            buf.append(ch)
            i += 1
    tail = "".join(buf)
    if tail.strip():
        stmts.append(tail)
    return stmts


def replace_do_blocks(sql: str) -> str:
    def _repl(m: re.Match) -> str:
        body = m.group(0)
        if "ai_kb_vector" in body and "content_text" in body:
            return AI_KB_VECTOR_ORACLE
        if "dup_tenant" in body and "V11 升级中止" in body:
            return V11_DUP_CHECK_PLACEHOLDER + "\n"
        return "-- skipped PostgreSQL DO block (Oracle)\n"

    return re.sub(r"DO\s+\$\$.*?END\s+\$\$\s*;", _repl, sql, flags=re.I | re.S)


def strip_comment_on_index(sql: str) -> str:
    """Oracle 支持 COMMENT ON TABLE / COLUMN，但不支持 COMMENT ON INDEX。"""
    return re.sub(r"COMMENT\s+ON\s+INDEX\s+[^;]+;", "", sql, flags=re.I)


def split_value_rows(body: str) -> list[str]:
    rows, buf, depth, in_str, quote = [], [], 0, False, ""
    i = 0
    while i < len(body):
        ch = body[i]
        if in_str:
            buf.append(ch)
            if ch == quote:
                if i + 1 < len(body) and body[i + 1] == quote:
                    buf.append(body[i + 1])
                    i += 2
                    continue
                in_str = False
            i += 1
            continue
        if ch in ("'", '"'):
            in_str, quote = True, ch
            buf.append(ch)
            i += 1
            continue
        if ch == "(":
            depth += 1
            buf.append(ch)
        elif ch == ")":
            depth -= 1
            buf.append(ch)
            if depth == 0:
                rows.append("".join(buf).strip())
                buf = []
        elif ch == "," and depth == 0:
            pass
        else:
            if depth > 0:
                buf.append(ch)
        i += 1
    if "".join(buf).strip():
        rows.append("".join(buf).strip())
    return [r for r in rows if r]


def split_csv(s: str) -> list[str]:
    out, buf, in_str, quote, depth = [], [], False, "", 0
    i = 0
    while i < len(s):
        ch = s[i]
        if in_str:
            buf.append(ch)
            if ch == quote:
                if i + 1 < len(s) and s[i + 1] == quote:
                    buf.append(s[i + 1])
                    i += 2
                    continue
                in_str = False
            i += 1
            continue
        if ch in ("'", '"'):
            in_str, quote = True, ch
            buf.append(ch)
        elif ch == "(":
            depth += 1
            buf.append(ch)
        elif ch == ")":
            depth -= 1
            buf.append(ch)
        elif ch == "," and depth == 0:
            out.append("".join(buf).strip())
            buf = []
        else:
            buf.append(ch)
        i += 1
    if buf:
        out.append("".join(buf).strip())
    return out


def convert_values_ctor(sql: str) -> str:
    def repl(m: re.Match) -> str:
        body = m.group("body").strip()
        alias = m.group("alias")
        cols = [c.strip() for c in m.group("cols").split(",")]
        rows = split_value_rows(body)
        selects = []
        for i, row in enumerate(rows):
            vals = split_csv(row.strip()[1:-1])
            if i == 0:
                parts = [f"{v} AS {c}" for v, c in zip(vals, cols)]
            else:
                parts = vals
            selects.append("SELECT " + ", ".join(parts) + " FROM DUAL")
        inner = "\n\tUNION ALL\n\t".join(selects)
        return f"FROM (\n\t{inner}\n) {alias}"

    return VALUES_RE.sub(repl, sql)


def _split_leading_comments(stmt: str) -> tuple[str, str]:
    lines = stmt.splitlines(keepends=True)
    idx = 0
    while idx < len(lines) and (not lines[idx].strip() or lines[idx].lstrip().startswith("--")):
        idx += 1
    return "".join(lines[:idx]), "".join(lines[idx:])


def convert_inserts_and_on_conflict(sql: str) -> str:
    """处理 ON CONFLICT DO NOTHING 与多行 INSERT ... VALUES，保证 Oracle 19c/23c 全兼容。"""
    out: list[str] = []
    for raw in split_statements(sql):
        prefix, body = _split_leading_comments(raw)
        stripped = body.strip()
        if not stripped:
            out.append(raw)
            continue

        # 1) INSERT INTO tbl (...) SELECT ... WHERE NOT EXISTS (...) ON CONFLICT (...) DO NOTHING
        if re.match(r"INSERT\s+INTO\b", stripped, re.I) and re.search(r"\bON\s+CONFLICT\b", stripped, re.I):
            if re.search(r"\bSELECT\b", stripped, re.I) and not re.match(
                r"INSERT\s+INTO\s+\w+\s*\([^)]+\)\s*VALUES\b", stripped, re.I
            ):
                cleaned = re.sub(
                    r"\s+ON\s+CONFLICT(?:\s*\([^)]+\))?\s+DO\s+NOTHING\s*;",
                    ";",
                    stripped,
                    flags=re.I | re.S,
                )
                out.append(prefix + cleaned + "\n")
                continue

            # 2) INSERT INTO tbl (cols) VALUES (r1), (r2) ON CONFLICT [(keys)] DO NOTHING;
            m = re.match(
                r"INSERT\s+INTO\s+(\w+)\s*\(([^)]+)\)\s*VALUES\s*(.+?)\s+ON\s+CONFLICT(?:\s*\(([^)]+)\))?\s+DO\s+NOTHING\s*;",
                stripped,
                re.I | re.S,
            )
            if m:
                tbl = m.group(1)
                cols = [c.strip() for c in m.group(2).split(",")]
                rows = split_value_rows(m.group(3).strip())
                key_cols = [c.strip() for c in m.group(4).split(",")] if m.group(4) else []
                selects = []
                for idx, row in enumerate(rows):
                    vals = split_csv(row.strip()[1:-1])
                    if idx == 0:
                        parts = [f"{v} AS {c}" for v, c in zip(vals, cols)]
                    else:
                        parts = vals
                    selects.append("SELECT " + ", ".join(parts) + " FROM DUAL")
                inner = "\n\tUNION ALL\n\t".join(selects)
                col_list = ", ".join(cols)
                v_cols = ", ".join(f"v.{c}" for c in cols)
                if key_cols:
                    cond = " AND ".join(f"x.{k} = v.{k}" for k in key_cols)
                elif tbl.lower() == "sys_param" and "param_key" in [c.lower() for c in cols]:
                    cond = "x.id = v.id OR (x.param_key = v.param_key AND x.is_deleted = 0)"
                else:
                    cond = f"x.{cols[0]} = v.{cols[0]}"
                converted = (
                    f"INSERT INTO {tbl} ({col_list})\n"
                    f"SELECT {v_cols}\n"
                    f"FROM (\n\t{inner}\n) v\n"
                    f"WHERE NOT EXISTS (SELECT 1 FROM {tbl} x WHERE {cond});"
                )
                out.append(prefix + converted + "\n")
                continue

        # 3) 普通多行 INSERT INTO tbl (cols) VALUES (r1), (r2), ...; -> 拆成单行 INSERT（19c/23c 通用）
        m_multi = re.match(
            r"INSERT\s+INTO\s+(\w+)\s*\(([^)]+)\)\s*VALUES\s*(.+?)\s*;",
            stripped,
            re.I | re.S,
        )
        if m_multi:
            tbl, cols_str, body_vals = m_multi.group(1), m_multi.group(2).strip(), m_multi.group(3).strip()
            rows = split_value_rows(body_vals)
            if len(rows) > 1:
                singles = [f"INSERT INTO {tbl} ({cols_str}) VALUES {r};" for r in rows]
                out.append(prefix + "\n".join(singles) + "\n")
                continue

        out.append(raw)
    return "".join(out)


def _insert_from_dual_in_select_where(stmt: str) -> str:
    """给 `INSERT INTO ... SELECT <exprs> WHERE ...`（顶层 SELECT 缺少 FROM）在顶层 WHERE 前补 FROM DUAL。"""
    m_sel = re.search(r"\bSELECT\b", stmt, re.I)
    if not m_sel:
        return stmt
    i = m_sel.end()
    n = len(stmt)
    depth = 0
    in_str = False
    has_top_from = False
    where_pos = -1
    while i < n:
        ch = stmt[i]
        if in_str:
            if ch == "'":
                if i + 1 < n and stmt[i + 1] == "'":
                    i += 2
                    continue
                in_str = False
            i += 1
            continue
        if ch == "'":
            in_str = True
            i += 1
            continue
        if ch == "-" and i + 1 < n and stmt[i + 1] == "-":
            nl = stmt.find("\n", i)
            i = n if nl == -1 else nl + 1
            continue
        if ch == "(":
            depth += 1
            i += 1
            continue
        if ch == ")":
            depth -= 1
            i += 1
            continue
        if depth == 0:
            if re.match(r"\bFROM\b", stmt[i:], re.I):
                has_top_from = True
                break
            if re.match(r"\bWHERE\b", stmt[i:], re.I):
                where_pos = i
                break
        i += 1
    if not has_top_from and where_pos != -1:
        return stmt[:where_pos] + "FROM DUAL\n" + stmt[where_pos:]
    return stmt


def ensure_from_dual(sql: str) -> str:
    """补齐 Oracle 必需的 FROM DUAL（含 SELECT 1、INSERT...SELECT...WHERE、无 FROM 的 UNION ALL 字面量子查询）。"""
    # 1) 独立 SELECT 1; -> SELECT 1 FROM DUAL;
    sql = re.sub(r"(?im)^(\s*)SELECT\s+1\s*;", r"\1SELECT 1 FROM DUAL;", sql)

    # 2) V13 等 inline (SELECT '...' AS a, '...' AS b UNION ALL SELECT '...', '...') 子查询
    def _union_dual(m: re.Match) -> str:
        inner = m.group(1)
        branches = re.split(r"(\bUNION\s+ALL\b|\bUNION\b)", inner, flags=re.I)
        fixed: list[str] = []
        for part in branches:
            if re.match(r"^\s*SELECT\b", part, re.I) and not re.search(r"\bFROM\b", part, re.I):
                fixed.append(part.rstrip() + " FROM DUAL ")
            else:
                fixed.append(part)
        return "(" + "".join(fixed).rstrip() + ")"

    sql = re.sub(
        r"\((\s*SELECT\s+'[^']*'[^()]*?\bUNION(?:\s+ALL)?\s+SELECT\s+'[^']*'[^()]*?)\)",
        _union_dual,
        sql,
        flags=re.I | re.S,
    )

    # 3) INSERT INTO ... SELECT ... WHERE ...（顶层无 FROM）
    out: list[str] = []
    for raw in split_statements(sql):
        prefix, body = _split_leading_comments(raw)
        if re.match(r"\s*INSERT\s+INTO\b", body, re.I) and re.search(r"\bSELECT\b", body, re.I):
            body = _insert_from_dual_in_select_where(body)
        out.append(prefix + body)
    return "".join(out)


def _convert_types_code(sql: str) -> str:
    # 先剥离 PostgreSQL ::type 强转，防止先替换类型名后残留 ::NUMBER(19)
    sql = re.sub(r"::(?:bigint|int8|int4|int2|int|integer|smallint|text|varchar|numeric|clob)", "", sql, flags=re.I)
    sql = re.sub(r"\bbpchar\s*\(", "CHAR(", sql, flags=re.I)
    sql = re.sub(r"\bbytea\b", "BLOB", sql, flags=re.I)
    sql = re.sub(r"\bjsonb?\b", "CLOB", sql, flags=re.I)
    sql = re.sub(r"\btext\b", "CLOB", sql, flags=re.I)
    sql = re.sub(r"\btimestamptz\b", "TIMESTAMP", sql, flags=re.I)
    sql = re.sub(r"\btimestamp\b", "TIMESTAMP", sql, flags=re.I)
    sql = re.sub(r"\bdouble\s+precision\b", "BINARY_DOUBLE", sql, flags=re.I)
    sql = re.sub(r"\bfloat8\b", "BINARY_DOUBLE", sql, flags=re.I)
    sql = re.sub(r"\bbigserial\b", "NUMBER(19) GENERATED BY DEFAULT AS IDENTITY", sql, flags=re.I)
    sql = re.sub(r"\bserial\b", "NUMBER(10) GENERATED BY DEFAULT AS IDENTITY", sql, flags=re.I)
    sql = re.sub(r"\bint8\b", "NUMBER(19)", sql, flags=re.I)
    sql = re.sub(r"\bbigint\b", "NUMBER(19)", sql, flags=re.I)
    sql = re.sub(r"\bint4\b", "NUMBER(10)", sql, flags=re.I)
    sql = re.sub(r"\binteger\b", "NUMBER(10)", sql, flags=re.I)
    sql = re.sub(r"\bint\b", "NUMBER(10)", sql, flags=re.I)
    sql = re.sub(r"\bint2\b", "NUMBER(5)", sql, flags=re.I)
    sql = re.sub(r"\bsmallint\b", "NUMBER(5)", sql, flags=re.I)
    sql = re.sub(r"\bboolean\b", "NUMBER(1)", sql, flags=re.I)
    sql = re.sub(r"\bvarchar\s*\(", "VARCHAR2(", sql, flags=re.I)
    sql = re.sub(r"\bDEFAULT\s+now\s*\(\s*\)", "DEFAULT SYSTIMESTAMP", sql, flags=re.I)
    sql = re.sub(r"\bnow\s*\(\s*\)", "SYSTIMESTAMP", sql, flags=re.I)
    sql = re.sub(r"\s+LIMIT\s+1\s*\)", " FETCH FIRST 1 ROWS ONLY)", sql, flags=re.I)
    sql = re.sub(r"\bTRUE\b", "1", sql)
    sql = re.sub(r"\bFALSE\b", "0", sql)
    return sql


def convert_types(sql: str) -> str:
    return transform_outside_strings(sql, _convert_types_code)


def reorder_not_null_default(sql: str) -> str:
    """Oracle 要求列定义中 DEFAULT 必须位于 NOT NULL 之前（正确处理带空格的字符串默认值如 'SELECT 1'）。"""
    return re.sub(
        r"\bNOT\s+NULL\s+DEFAULT\s+('(?:''|[^'])*'|\w+\s*\([^)]*\)|[^\s,;]+)",
        r"DEFAULT \1 NOT NULL",
        sql,
        flags=re.I,
    )


def convert_indexes_and_alters(sql: str) -> str:
    # 1) CREATE UNIQUE INDEX ... WHERE <cond> -> Oracle 函数唯一索引
    #    注意：Oracle 将空串 '' 视为 NULL，phone <> '' 恒为 UNKNOWN，故剥离 `AND col <> ''`
    def _unique_partial(m: re.Match) -> str:
        idx_name = m.group(1)
        table = m.group(2)
        cols = [c.strip() for c in m.group(3).split(",")]
        cond = re.sub(r"\s+AND\s+\w+\s*<>\s*''", "", m.group(4).strip(), flags=re.I)
        exprs = ", ".join(f"CASE WHEN {cond} THEN {c} END" for c in cols)
        return f"CREATE UNIQUE INDEX {idx_name} ON {table} ({exprs})"

    sql = re.sub(
        r"CREATE\s+UNIQUE\s+INDEX\s+(?:IF\s+NOT\s+EXISTS\s+)?(\w+)\s+ON\s+(\w+)\s*\(([^)]+)\)\s+WHERE\s+([^\n;]+)",
        _unique_partial,
        sql,
        flags=re.I,
    )

    # 2) 普通部分索引：去掉 WHERE 与 IF NOT EXISTS
    sql = re.sub(
        r"(CREATE\s+INDEX\s+)(?:IF\s+NOT\s+EXISTS\s+)?(\w+\s+ON\s+\w+\s*(?:USING\s+\w+\s*)?\([^)]+\))\s+WHERE\s+[^\n;]+",
        r"\1\2",
        sql,
        flags=re.I,
    )

    # 3) 剩余 CREATE [UNIQUE] INDEX IF NOT EXISTS -> 去掉 IF NOT EXISTS
    sql = re.sub(
        r"CREATE\s+(UNIQUE\s+)?INDEX\s+IF\s+NOT\s+EXISTS\s+",
        lambda m: f"CREATE {m.group(1) or ''}INDEX ",
        sql,
        flags=re.I,
    )

    # 4) 去掉 USING btree
    sql = re.sub(r"\s+USING\s+btree\b", "", sql, flags=re.I)

    # 5) CREATE TABLE IF NOT EXISTS -> CREATE TABLE（兼容 Oracle 19c 与 23c）
    sql = re.sub(r"CREATE\s+TABLE\s+IF\s+NOT\s+EXISTS\s+", "CREATE TABLE ", sql, flags=re.I)

    # 6) ALTER TABLE ... ADD COLUMN [IF NOT EXISTS] -> ADD（Oracle 禁用 COLUMN 关键字）
    sql = re.sub(
        r"ALTER\s+TABLE\s+(\w+)\s+ADD\s+COLUMN\s+(?:IF\s+NOT\s+EXISTS\s+)?",
        r"ALTER TABLE \1 ADD ",
        sql,
        flags=re.I,
    )

    # 7) ALTER TABLE ... ALTER COLUMN col TYPE type -> MODIFY col type
    sql = re.sub(
        r"ALTER\s+TABLE\s+(\w+)\s+ALTER\s+COLUMN\s+(\w+)\s+TYPE\s+([^;]+)",
        r"ALTER TABLE \1 MODIFY \2 \3",
        sql,
        flags=re.I,
    )

    # 8) ALTER TABLE ... DROP CONSTRAINT IF EXISTS -> DROP CONSTRAINT
    sql = re.sub(
        r"ALTER\s+TABLE\s+(\w+)\s+DROP\s+CONSTRAINT\s+IF\s+EXISTS\s+",
        r"ALTER TABLE \1 DROP CONSTRAINT ",
        sql,
        flags=re.I,
    )

    # 9) DROP INDEX IF EXISTS -> DROP INDEX（兼容 19c/23c；基线中 3 处均为已建索引）
    sql = re.sub(r"DROP\s+INDEX\s+IF\s+EXISTS\s+", "DROP INDEX ", sql, flags=re.I)

    return sql


def name_inline_unique(sql: str) -> str:
    """将列内联 UNIQUE 改为显式 CONSTRAINT <table>_<col>_key UNIQUE (<col>)，避免 Oracle 自动命名为 SYS_C*。"""
    lines = sql.splitlines(keepends=True)
    out: list[str] = []
    i = 0
    while i < len(lines):
        header = re.match(r"CREATE\s+TABLE\s+(\w+)\s*\(", lines[i], re.I)
        if not header:
            out.append(lines[i])
            i += 1
            continue
        table = header.group(1)
        block = [lines[i]]
        i += 1
        while i < len(lines) and not re.match(r"\s*\);", lines[i]):
            block.append(lines[i])
            i += 1
        end = lines[i] if i < len(lines) else ""
        if i < len(lines):
            i += 1
        constraints: list[str] = []
        body: list[str] = [block[0]]
        for line in block[1:]:
            col = re.match(r"(\s*)(\w+)(\s+.*)\s+UNIQUE\s*,?\s*$", line.rstrip("\n"), re.I)
            if col and "CONSTRAINT" not in line.upper():
                constraints.append(f"\tCONSTRAINT {table}_{col.group(2)}_key UNIQUE ({col.group(2)})")
                body.append(f"{col.group(1)}{col.group(2)}{col.group(3).rstrip()},\n")
            else:
                body.append(line)
        if constraints:
            last = body[-1].rstrip("\n")
            if not last.rstrip().endswith(","):
                body[-1] = last + ",\n"
            for idx, constraint in enumerate(constraints):
                suffix = "," if idx < len(constraints) - 1 else ""
                body.append(constraint + suffix + "\n")
        out.extend(body)
        if end:
            out.append(end)
    return "".join(out)


def skip_existing_columns(sql: str) -> str:
    """基线把历史 ALTER 拼进同一个文件；列已在 CREATE TABLE 中时跳过重复 ADD，防 ORA-01430。"""
    columns: dict[str, set[str]] = {}
    kept: list[str] = []
    for raw in split_statements(sql):
        create = re.search(r"CREATE\s+TABLE\s+(\w+)\s*\((.*)\)\s*;", raw, re.I | re.S)
        if create:
            table = create.group(1).lower()
            cols = columns.setdefault(table, set())
            for line in create.group(2).splitlines():
                name = re.match(r'\s*"?(\w+)"?\s+', line)
                if name and name.group(1).upper() not in {"CONSTRAINT", "PRIMARY", "UNIQUE", "CHECK", "FOREIGN"}:
                    cols.add(name.group(1).lower())
        add = re.search(r'ALTER\s+TABLE\s+(\w+)\s+ADD\s+"?(\w+)"?\s+', raw, re.I)
        if add and add.group(2).lower() in columns.get(add.group(1).lower(), set()):
            prefix, _ = _split_leading_comments(raw)
            if prefix.strip():
                kept.append(prefix)
            continue
        if add:
            columns.setdefault(add.group(1).lower(), set()).add(add.group(2).lower())
        kept.append(raw)
    return "".join(kept)


def convert(sql: str) -> str:
    sql = replace_do_blocks(sql)
    sql = strip_comment_on_index(sql)
    sql = convert_values_ctor(sql)
    sql = convert_inserts_and_on_conflict(sql)
    sql = ensure_from_dual(sql)
    sql = convert_indexes_and_alters(sql)
    sql = convert_types(sql)
    sql = reorder_not_null_default(sql)
    sql = name_inline_unique(sql)
    sql = skip_existing_columns(sql)
    sql = sql.replace(V11_DUP_CHECK_PLACEHOLDER, V11_DUP_CHECK_ORACLE)
    sql = re.sub(r"[ \t]+\n", "\n", sql)
    sql = re.sub(r"\n{3,}", "\n\n", sql)
    return HEADER + sql.strip() + "\n"


def main() -> None:
    DST.mkdir(parents=True, exist_ok=True)
    kept = 0
    for p in sorted(SRC.glob("V*.sql")):
        out = DST / p.name
        if out.exists() and MANUAL_MARK in out.read_text(encoding="utf-8"):
            kept += 1
            print("KEPT", out.name, "(手工维护)")
            continue
        out.write_text(convert(p.read_text(encoding="utf-8")), encoding="utf-8")
        print("WROTE", out.name)
    print("DONE", len(list(DST.glob("V*.sql"))), "KEPT", kept)


if __name__ == "__main__":
    main()
