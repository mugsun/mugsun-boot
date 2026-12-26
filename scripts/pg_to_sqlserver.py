#!/usr/bin/env python3
"""Convert PostgreSQL Flyway scripts to Microsoft SQL Server 2022 (T-SQL) syntax."""
from __future__ import annotations

import re
from pathlib import Path

_DB = Path(__file__).resolve().parents[1] / "mugsun-boot-core/src/main/resources/db"
SRC = _DB / "migration"
DST = _DB / "migration-sqlserver"

HEADER = (
    "-- 由 scripts/pg_to_sqlserver.py 从 db/migration 转换（SQL Server 2022 T-SQL）。\n"
    "-- 不引用 pg_catalog / ON CONFLICT / SERIAL / TIMESTAMPTZ / JSONB / BYTEA / LIMIT；\n"
    "-- 软删除唯一约束采用 SQL Server 原生筛选唯一索引 CREATE UNIQUE INDEX ... WHERE is_deleted = 0。\n\n"
)

MANUAL_MARK = "pg2sqlserver: manual"

AI_KB_VECTOR_SQLSERVER = """-- SQL Server 无 pgvector 扩展，按非向量路径补齐 ai_knowledge_asset.content_text 与 ai_kb_vector 元数据表
IF COL_LENGTH(N'dbo.ai_knowledge_asset', N'content_text') IS NULL
ALTER TABLE ai_knowledge_asset ADD content_text NVARCHAR(MAX);
GO

IF OBJECT_ID(N'dbo.ai_kb_vector', N'U') IS NULL
CREATE TABLE ai_kb_vector (
\tid              BIGINT PRIMARY KEY,
\ttenant_id       NVARCHAR(12),
\tknowledge_id    BIGINT NOT NULL,
\tsegment_id      BIGINT NOT NULL,
\tasset_id        BIGINT,
\tdims            INT NOT NULL DEFAULT 768,
\tcontent_preview NVARCHAR(512),
\tcreate_time     DATETIME2,
\tupdate_time     DATETIME2,
\tis_deleted      INT NOT NULL DEFAULT 0
);
GO

CREATE UNIQUE INDEX uk_ai_kb_vector_seg ON ai_kb_vector (segment_id) WHERE is_deleted = 0;
CREATE INDEX idx_ai_kb_vector_kb ON ai_kb_vector (knowledge_id) WHERE is_deleted = 0;
GO
"""

V11_DUP_CHECK_PLACEHOLDER = "-- __SQLSERVER_V11_DUP_TENANT_CHECK__"

V11_DUP_CHECK_SQLSERVER = """IF EXISTS (SELECT tenant_code FROM sys_tenant GROUP BY tenant_code HAVING COUNT(*) > 1)
\tTHROW 50001, N'V11 升级中止：sys_tenant 存在重复租户编号（含已删除行），全量唯一索引建不了。请按 https://docs.mugsun.com/boot/upgrade 处理后再重新执行迁移', 1;
GO"""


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


def _split_leading_comments(stmt: str) -> tuple[str, str]:
    lines = stmt.splitlines(keepends=True)
    idx = 0
    while idx < len(lines) and (not lines[idx].strip() or lines[idx].lstrip().startswith("--")):
        idx += 1
    return "".join(lines[:idx]), "".join(lines[idx:])


def strip_comments_on(sql: str) -> str:
    """移除 PostgreSQL 专属 COMMENT ON TABLE / COLUMN / INDEX 语句。"""
    out: list[str] = []
    i = 0
    n = len(sql)
    pattern = re.compile(r"COMMENT\s+ON\s+(?:TABLE|COLUMN|INDEX)\s+", re.I)
    while i < n:
        m = pattern.search(sql, i)
        if not m:
            out.append(sql[i:])
            break
        out.append(sql[i:m.start()])
        j = m.end()
        in_str = False
        while j < n:
            ch = sql[j]
            if in_str:
                if ch == "'":
                    if j + 1 < n and sql[j + 1] == "'":
                        j += 2
                        continue
                    in_str = False
            else:
                if ch == "'":
                    in_str = True
                elif ch == ";":
                    j += 1
                    break
            j += 1
        i = j
    return "".join(out)


def replace_do_blocks(sql: str) -> str:
    def _repl(m: re.Match) -> str:
        body = m.group(0)
        if "ai_kb_vector" in body and "content_text" in body:
            return AI_KB_VECTOR_SQLSERVER
        if "dup_tenant" in body and "V11 升级中止" in body:
            return V11_DUP_CHECK_PLACEHOLDER + "\n"
        return "-- skipped PostgreSQL DO block (SQL Server)\n"

    return re.sub(r"DO\s+\$\$.*?END\s+\$\$\s*;", _repl, sql, flags=re.I | re.S)


def convert_on_conflict(sql: str) -> str:
    """将 ON CONFLICT DO NOTHING 转为 SQL Server 原生 VALUES + WHERE NOT EXISTS。"""
    out: list[str] = []
    for raw in split_statements(sql):
        prefix, body = _split_leading_comments(raw)
        stripped = body.strip()
        if not stripped or not re.search(r"\bON\s+CONFLICT\b", stripped, re.I):
            out.append(raw)
            continue

        # 1) INSERT ... SELECT ... WHERE NOT EXISTS (...) ON CONFLICT (...) DO NOTHING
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

        # 2) INSERT INTO tbl (cols) VALUES (...) ON CONFLICT [(keys)] DO NOTHING;
        m = re.match(
            r"INSERT\s+INTO\s+(\w+)\s*\(([^)]+)\)\s*VALUES\s*(.+?)\s+ON\s+CONFLICT(?:\s*\(([^)]+)\))?\s+DO\s+NOTHING\s*;",
            stripped,
            re.I | re.S,
        )
        if m:
            tbl = m.group(1)
            cols = [c.strip() for c in m.group(2).split(",")]
            values_body = m.group(3).strip()
            key_cols = [c.strip() for c in m.group(4).split(",")] if m.group(4) else []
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
                f"FROM (VALUES\n{values_body}\n) AS v({col_list})\n"
                f"WHERE NOT EXISTS (SELECT 1 FROM {tbl} x WHERE {cond});"
            )
            out.append(prefix + converted + "\n")
            continue

        out.append(raw)
    return "".join(out)


def _convert_types_code(sql: str) -> str:
    # 先剥离 PostgreSQL ::type 强转，避免类型替换后残留 ::NVARCHAR(MAX) 等
    sql = re.sub(r"::(?:bigint|int8|int4|int2|int|integer|smallint|text|varchar|numeric|nvarchar)", "", sql, flags=re.I)
    sql = re.sub(r"\bbpchar\s*\(", "NCHAR(", sql, flags=re.I)
    sql = re.sub(r"\bbytea\b", "VARBINARY(MAX)", sql, flags=re.I)
    sql = re.sub(r"\bjsonb?\b", "NVARCHAR(MAX)", sql, flags=re.I)
    sql = re.sub(r"\btext\b", "NVARCHAR(MAX)", sql, flags=re.I)
    sql = re.sub(r"\btimestamptz\b", "DATETIME2", sql, flags=re.I)
    sql = re.sub(r"\btimestamp\b", "DATETIME2", sql, flags=re.I)
    sql = re.sub(r"\bdouble\s+precision\b", "FLOAT", sql, flags=re.I)
    sql = re.sub(r"\bfloat8\b", "FLOAT", sql, flags=re.I)
    sql = re.sub(r"\bbigserial\b", "BIGINT IDENTITY(1,1)", sql, flags=re.I)
    sql = re.sub(r"\bserial\b", "INT IDENTITY(1,1)", sql, flags=re.I)
    sql = re.sub(r"\bint8\b", "BIGINT", sql, flags=re.I)
    sql = re.sub(r"\bint4\b", "INT", sql, flags=re.I)
    sql = re.sub(r"\bint2\b", "SMALLINT", sql, flags=re.I)
    sql = re.sub(r"\bboolean\b", "BIT", sql, flags=re.I)
    sql = re.sub(r"\bvarchar\s*\(", "NVARCHAR(", sql, flags=re.I)
    sql = re.sub(r"\bDEFAULT\s+now\s*\(\s*\)", "DEFAULT SYSDATETIME()", sql, flags=re.I)
    sql = re.sub(r"\bnow\s*\(\s*\)", "SYSDATETIME()", sql, flags=re.I)
    sql = re.sub(r"\bTRUE\b", "1", sql)
    sql = re.sub(r"\bFALSE\b", "0", sql)
    return sql


def convert_types_and_literals(sql: str) -> str:
    # 1) ANSI DATE 'YYYY-MM-DD' -> CAST('YYYY-MM-DD' AS DATE)（SQL Server 不支持 DATE '...' 字面量）
    sql = re.sub(r"\bDATE\s+'(\d{4}-\d{2}-\d{2})'", r"CAST('\1' AS DATE)", sql, flags=re.I)

    # 2) 子查询 LIMIT 1 -> SELECT TOP 1 ...
    sql = re.sub(
        r"\(\s*SELECT\s+(?!TOP\b)(.+?)\s+LIMIT\s+1\s*\)",
        r"(SELECT TOP 1 \1)",
        sql,
        flags=re.I,
    )

    # 3) 类型与函数替换（仅字符串与注释之外）
    sql = transform_outside_strings(sql, _convert_types_code)
    return sql


def prefix_unicode_literals(sql: str) -> str:
    """对包含非 ASCII 字符（如中文）的单引号字面量加 N 前缀，保证任意排序规则下 NVARCHAR 无乱码。"""
    out: list[str] = []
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
            lit = sql[i:j]
            already_n = out and out[-1].endswith(("N", "n")) and (
                len(out[-1]) == 1 or not out[-1][-2].isalnum()
            )
            if not already_n and any(ord(c) > 127 for c in lit):
                out.append("N" + lit)
            else:
                out.append(lit)
            i = j
        elif ch == "-" and i + 1 < n and sql[i + 1] == "-":
            j = sql.find("\n", i)
            if j == -1:
                j = n
            out.append(sql[i:j])
            i = j
        else:
            out.append(ch)
            i += 1
    return "".join(out)


def convert_indexes_and_alters(sql: str) -> str:
    # 1) CREATE [UNIQUE] INDEX IF NOT EXISTS -> 去掉 IF NOT EXISTS（SQL Server 2022 支持原生 WHERE 筛选索引）
    sql = re.sub(
        r"CREATE\s+(UNIQUE\s+)?INDEX\s+IF\s+NOT\s+EXISTS\s+",
        lambda m: f"CREATE {m.group(1) or ''}INDEX ",
        sql,
        flags=re.I,
    )

    # 2) 去掉 USING btree
    sql = re.sub(r"\s+USING\s+btree\b", "", sql, flags=re.I)

    # 3) uk_oper_log_chain_prev：SQL Server 非筛选唯一索引只允许单个 NULL，补 WHERE chain_prev IS NOT NULL
    sql = re.sub(
        r"(CREATE\s+UNIQUE\s+INDEX\s+uk_oper_log_chain_prev\s+ON\s+sys_oper_log\s*\(\s*chain_prev\s*\))\s*;",
        r"\1 WHERE chain_prev IS NOT NULL;",
        sql,
        flags=re.I,
    )

    # 4) ALTER TABLE tbl ADD COLUMN [IF NOT EXISTS] col <def>; -> IF COL_LENGTH(...) IS NULL + ADD（无 COLUMN 关键字）
    def _alter_add(m: re.Match) -> str:
        tbl, col, rest = m.group(1), m.group(2), m.group(3).strip()
        return (
            f"IF COL_LENGTH(N'dbo.{tbl}', N'{col}') IS NULL\n"
            f"ALTER TABLE {tbl} ADD {col} {rest};\nGO"
        )

    sql = re.sub(
        r"ALTER\s+TABLE\s+(\w+)\s+ADD\s+COLUMN\s+(?:IF\s+NOT\s+EXISTS\s+)?(\w+)\s+([^;]+);",
        _alter_add,
        sql,
        flags=re.I,
    )

    # 5) ALTER TABLE tbl ALTER COLUMN col TYPE new_type; -> ALTER TABLE tbl ALTER COLUMN col new_type;
    sql = re.sub(
        r"ALTER\s+TABLE\s+(\w+)\s+ALTER\s+COLUMN\s+(\w+)\s+TYPE\s+([^;]+);",
        r"ALTER TABLE \1 ALTER COLUMN \2 \3;\nGO",
        sql,
        flags=re.I,
    )

    # 6) ALTER TABLE tbl DROP CONSTRAINT [IF EXISTS] cname; -> DROP CONSTRAINT IF EXISTS cname;
    sql = re.sub(
        r"ALTER\s+TABLE\s+(\w+)\s+DROP\s+CONSTRAINT\s+(?:IF\s+EXISTS\s+)?(\w+)\s*;",
        r"ALTER TABLE \1 DROP CONSTRAINT IF EXISTS \2;\nGO",
        sql,
        flags=re.I,
    )

    return sql


def wrap_create_tables_and_inline_unique(sql: str) -> str:
    """为 CREATE TABLE 补 IF OBJECT_ID(N'dbo.tbl', N'U') IS NULL 与命名内联 UNIQUE，末尾加 GO。"""
    lines = sql.splitlines(keepends=True)
    out: list[str] = []
    i = 0
    while i < len(lines):
        header = re.match(r"CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?(\w+)\s*\(", lines[i], re.I)
        if not header:
            out.append(lines[i])
            i += 1
            continue
        table = header.group(1)
        already_guarded = bool(out and re.search(r"IF\s+OBJECT_ID\s*\(", out[-1], re.I))
        block = [f"CREATE TABLE {table} (\n"]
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
        if not already_guarded:
            out.append(f"IF OBJECT_ID(N'dbo.{table}', N'U') IS NULL\n")
        out.extend(body)
        if end:
            out.append(end)
            if not already_guarded:
                out.append("GO\n")
    return "".join(out)


def rewrite_drop_index_with_table(sql: str) -> str:
    """SQL Server 的 DROP INDEX 必须带 ON <table>（2016+/2022 支持 DROP INDEX IF EXISTS idx ON tbl）。"""
    index_table: dict[str, str] = {}
    out_lines: list[str] = []
    for line in sql.splitlines(keepends=True):
        cm = re.search(r"CREATE\s+(?:UNIQUE\s+)?INDEX\s+(\w+)\s+ON\s+(\w+)\b", line, re.I)
        if cm:
            index_table[cm.group(1).lower()] = cm.group(2)
        dm = re.match(r"(\s*)DROP\s+INDEX\s+(?:IF\s+EXISTS\s+)?(\w+)\s*;", line, re.I)
        if dm:
            idx = dm.group(2)
            tbl = index_table.get(idx.lower())
            if tbl:
                out_lines.append(f"{dm.group(1)}DROP INDEX IF EXISTS {idx} ON {tbl};\n")
                continue
        out_lines.append(line)
    return "".join(out_lines)


def skip_existing_columns(sql: str) -> str:
    """基线把历史 ALTER 拼进同一个文件；列已在 CREATE TABLE 中时跳过重复 ADD（避免多余 IF COL_LENGTH）。"""
    columns: dict[str, set[str]] = {}
    kept: list[str] = []
    for raw in split_statements(sql):
        create = re.search(r"CREATE\s+TABLE\s+(\w+)\s*\((.*)\)\s*;", raw, re.I | re.S)
        if create:
            table = create.group(1).lower()
            cols = columns.setdefault(table, set())
            for line in create.group(2).splitlines():
                name = re.match(r"\s*(\w+)\s+", line)
                if name and name.group(1).upper() not in {"CONSTRAINT", "PRIMARY", "UNIQUE", "CHECK", "FOREIGN"}:
                    cols.add(name.group(1).lower())
        add = re.search(r"ALTER\s+TABLE\s+(\w+)\s+ADD\s+(\w+)\s+", raw, re.I)
        if add and add.group(2).lower() in columns.get(add.group(1).lower(), set()):
            # 保留前导注释（去除 IF COL_LENGTH 行）
            prefix, _ = _split_leading_comments(raw)
            if prefix.strip():
                kept.append(prefix)
            continue
        if add:
            columns.setdefault(add.group(1).lower(), set()).add(add.group(2).lower())
        kept.append(raw)
    # 清理被跳过 ALTER 遗留的连续 GO
    joined = "".join(kept)
    joined = re.sub(r"(?m)(?:^GO\s*\n){2,}", "GO\n", joined)
    return joined


def convert(sql: str) -> str:
    sql = replace_do_blocks(sql)
    sql = strip_comments_on(sql)
    sql = convert_on_conflict(sql)
    sql = convert_types_and_literals(sql)
    sql = convert_indexes_and_alters(sql)
    sql = wrap_create_tables_and_inline_unique(sql)
    sql = rewrite_drop_index_with_table(sql)
    sql = skip_existing_columns(sql)
    sql = prefix_unicode_literals(sql)
    sql = sql.replace(V11_DUP_CHECK_PLACEHOLDER, V11_DUP_CHECK_SQLSERVER)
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
