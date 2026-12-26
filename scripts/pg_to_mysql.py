#!/usr/bin/env python3
"""Convert PostgreSQL Flyway scripts to MySQL 8.0+/8.4 syntax."""
from __future__ import annotations

import re
from pathlib import Path

_DB = Path(__file__).resolve().parents[1] / "mugsun-boot-core/src/main/resources/db"
SRC = _DB / "migration"
DST = _DB / "migration-mysql"

HEADER = (
    "-- 由 scripts/pg_to_mysql.py 从 db/migration 转换（MySQL 8.0+/8.4）。\n"
    "-- 不引用 pg_catalog / ON CONFLICT / WHERE 部分索引 / VALUES 行构造器；\n"
    "-- 软删除唯一约束采用 MySQL 8 函数唯一索引 (CASE WHEN is_deleted = 0 THEN col END)。\n\n"
)

MANUAL_MARK = "pg2mysql: manual"

VALUES_RE = re.compile(
    r"FROM\s*\(\s*VALUES\s*(?P<body>.*?)\s*\)\s*AS\s+(?P<alias>\w+)\s*\((?P<cols>[^)]+)\)",
    re.IGNORECASE | re.DOTALL,
)

# MySQL 8.4 保留字（只针对建表/索引中实际可能出现的列名）
MYSQL_RESERVED_COLS = {
    "rank", "groups", "system", "function", "row", "rows", "window",
    "lead", "lag", "recursive", "virtual", "key", "order", "desc",
    "condition", "read", "write", "sensitive", "usage", "schema",
    "precision", "interval", "range", "match", "change", "check",
    "default", "index", "show", "sql", "explain", "describe", "limit",
    "offset", "option", "separator", "spatial", "stored", "trigger",
    "generated", "grouping", "cube", "lateral", "empty", "member",
}

AI_KB_VECTOR_MYSQL = """-- MySQL 无 pgvector 扩展，按非向量路径补齐 ai_knowledge_asset.content_text 与 ai_kb_vector 元数据表
ALTER TABLE ai_knowledge_asset ADD COLUMN content_text LONGTEXT;

CREATE TABLE IF NOT EXISTS ai_kb_vector (
\tid              BIGINT PRIMARY KEY,
\ttenant_id       VARCHAR(12),
\tknowledge_id    BIGINT NOT NULL,
\tsegment_id      BIGINT NOT NULL,
\tasset_id        BIGINT,
\tdims            INT NOT NULL DEFAULT 768,
\tcontent_preview VARCHAR(512),
\tcreate_time     DATETIME,
\tupdate_time     DATETIME,
\tis_deleted      INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE UNIQUE INDEX uk_ai_kb_vector_seg ON ai_kb_vector ((CASE WHEN is_deleted = 0 THEN segment_id END));
CREATE INDEX idx_ai_kb_vector_kb ON ai_kb_vector (knowledge_id);
"""


def strip_comments_on(sql: str) -> str:
    """移除 PostgreSQL 专属 COMMENT ON TABLE / COLUMN 语句。"""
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
            return AI_KB_VECTOR_MYSQL
        return "-- skipped PostgreSQL DO block (MySQL)\n"

    return re.sub(r"DO\s+\$\$.*?END\s+\$\$\s*;", _repl, sql, flags=re.I | re.S)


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


def _convert_types_code(sql: str) -> str:
    sql = re.sub(r"\bbpchar\s*\(", "CHAR(", sql, flags=re.I)
    sql = re.sub(r"\bbytea\b", "LONGBLOB", sql, flags=re.I)
    sql = re.sub(r"\bjsonb?\b", "LONGTEXT", sql, flags=re.I)
    sql = re.sub(r"\btext\b", "LONGTEXT", sql, flags=re.I)
    sql = re.sub(r"\btimestamptz\b", "DATETIME", sql, flags=re.I)
    sql = re.sub(r"\btimestamp\b", "DATETIME", sql, flags=re.I)
    sql = re.sub(r"\bdouble\s+precision\b", "DOUBLE", sql, flags=re.I)
    sql = re.sub(r"\bfloat8\b", "DOUBLE", sql, flags=re.I)
    sql = re.sub(r"\bbigserial\b", "BIGINT AUTO_INCREMENT", sql, flags=re.I)
    sql = re.sub(r"\bserial\b", "INT AUTO_INCREMENT", sql, flags=re.I)
    sql = re.sub(r"\bint8\b", "BIGINT", sql, flags=re.I)
    sql = re.sub(r"\bint4\b", "INT", sql, flags=re.I)
    sql = re.sub(r"\bint2\b", "SMALLINT", sql, flags=re.I)
    sql = re.sub(r"\bsmallint\b", "SMALLINT", sql, flags=re.I)
    sql = re.sub(r"\bbigint\b", "BIGINT", sql, flags=re.I)
    sql = re.sub(r"\bboolean\b", "TINYINT(1)", sql, flags=re.I)
    sql = re.sub(r"\bvarchar\s*\(", "VARCHAR(", sql, flags=re.I)
    sql = re.sub(r"::(?:bigint|int|integer|text|varchar|numeric|longtext)", "", sql, flags=re.I)
    sql = re.sub(r"\bDEFAULT\s+now\s*\(\s*\)", "DEFAULT CURRENT_TIMESTAMP", sql, flags=re.I)
    sql = re.sub(r"\bTRUE\b", "1", sql)
    sql = re.sub(r"\bFALSE\b", "0", sql)
    return sql


def convert_types(sql: str) -> str:
    sql = transform_outside_strings(sql, _convert_types_code)
    # MySQL 8: TEXT/LONGTEXT DEFAULT 字面量需加括号表达默认值
    sql = re.sub(
        r"\b(LONGTEXT(?:\s+NOT\s+NULL)?)\s+DEFAULT\s+('(?:''|[^'])*')",
        r"\1 DEFAULT (\2)",
        sql,
        flags=re.I,
    )
    return sql


def convert_on_conflict(sql: str) -> str:
    def _nothing(m: re.Match) -> str:
        stmt = m.group(1)
        return re.sub(r"(?i)\bINSERT\s+INTO\b", "INSERT IGNORE INTO", stmt, count=1)

    sql = re.sub(
        r"(INSERT\s+INTO\s+\w+\b[^;]*?)\s+ON\s+CONFLICT(?:\s*\([^)]+\))?\s+DO\s+NOTHING",
        _nothing,
        sql,
        flags=re.I | re.S,
    )
    return sql


def convert_indexes_and_alters(sql: str) -> str:
    # 1) CREATE UNIQUE INDEX ... WHERE <cond> -> MySQL 8 函数唯一索引
    def _unique_partial(m: re.Match) -> str:
        idx_name = m.group(1)
        table = m.group(2)
        cols = [c.strip() for c in m.group(3).split(",")]
        cond = m.group(4).strip()
        exprs = ", ".join(f"(CASE WHEN {cond} THEN {c} END)" for c in cols)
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

    # 4) 去掉 USING btree（InnoDB 默认即为 BTREE）
    sql = re.sub(r"\s+USING\s+btree\b", "", sql, flags=re.I)

    # 5) ALTER TABLE ... ADD COLUMN IF NOT EXISTS -> ADD COLUMN
    sql = re.sub(
        r"ALTER\s+TABLE\s+(\w+)\s+ADD\s+COLUMN\s+IF\s+NOT\s+EXISTS\s+",
        r"ALTER TABLE \1 ADD COLUMN ",
        sql,
        flags=re.I,
    )

    # 6) ALTER TABLE ... ALTER COLUMN col TYPE type -> MODIFY COLUMN col type
    sql = re.sub(
        r"ALTER\s+TABLE\s+(\w+)\s+ALTER\s+COLUMN\s+(\w+)\s+TYPE\s+([^;]+)",
        r"ALTER TABLE \1 MODIFY COLUMN \2 \3",
        sql,
        flags=re.I,
    )

    # 7) ALTER TABLE ... DROP CONSTRAINT [IF EXISTS] name -> DROP INDEX name
    sql = re.sub(
        r"ALTER\s+TABLE\s+(\w+)\s+DROP\s+CONSTRAINT\s+(?:IF\s+EXISTS\s+)?(\w+)",
        r"ALTER TABLE \1 DROP INDEX \2",
        sql,
        flags=re.I,
    )

    return sql


def rewrite_drop_index_with_table(sql: str) -> str:
    """MySQL 的 DROP INDEX 必须带 ON <table> 且无 IF EXISTS。"""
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
                out_lines.append(f"{dm.group(1)}DROP INDEX {idx} ON {tbl};\n")
                continue
        out_lines.append(line)
    return "".join(out_lines)


def name_inline_unique_and_engine(sql: str) -> str:
    """将列内联 UNIQUE 改为显式 CONSTRAINT <table>_<col>_key UNIQUE (<col>)，并附加 InnoDB + utf8mb4。"""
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
        block = [lines[i]]
        i += 1
        while i < len(lines) and not re.match(r"\s*\)\s*(?:ENGINE=[^;]+)?;", lines[i], re.I):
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
            if "ENGINE=" in end.upper():
                out.append(end)
            else:
                out.append(") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;\n")
    return "".join(out)


def quote_reserved_columns(sql: str) -> str:
    """给建表列定义中的 MySQL 8 保留字列名加反引号。"""
    lines = sql.splitlines(keepends=True)
    in_table = False
    out: list[str] = []
    for line in lines:
        if re.match(r"\s*CREATE\s+TABLE\b", line, re.I):
            in_table = True
            out.append(line)
            continue
        if in_table and re.match(r"\s*\)\s*(?:ENGINE=|;)", line, re.I):
            in_table = False
            out.append(line)
            continue
        if in_table:
            m = re.match(r"^(\s+)([a-zA-Z_][a-zA-Z0-9_]*)(\s+(?:BIGINT|INT|SMALLINT|TINYINT|VARCHAR|CHAR|LONGTEXT|TEXT|DATETIME|DATE|DOUBLE|DECIMAL|NUMERIC|LONGBLOB)\b.*)$", line, re.I)
            if m and m.group(2).lower() in MYSQL_RESERVED_COLS:
                out.append(f"{m.group(1)}`{m.group(2)}`{m.group(3)}\n")
                continue
        out.append(line)
    return "".join(out)


def skip_existing_columns(sql: str) -> str:
    """基线把历史 ALTER 拼进同一个文件；列已在 CREATE TABLE 中时跳过重复 ADD COLUMN。"""
    columns: dict[str, set[str]] = {}
    kept: list[str] = []
    for stmt in re.split(r";\s*\n", sql):
        create = re.search(
            r"CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?(\w+)\s*\((.*)\)\s*(?:ENGINE=[^\n;]*)?$",
            stmt,
            re.I | re.S,
        )
        if create:
            table = create.group(1).lower()
            cols = columns.setdefault(table, set())
            for line in create.group(2).splitlines():
                name = re.match(r"\s*`?(\w+)`?\s+", line)
                if name and name.group(1).upper() not in {"CONSTRAINT", "PRIMARY", "UNIQUE", "CHECK", "FOREIGN", "KEY", "INDEX"}:
                    cols.add(name.group(1).lower())
        add = re.search(r"ALTER\s+TABLE\s+(\w+)\s+ADD\s+(?:COLUMN\s+)?`?(\w+)`?\s+", stmt, re.I)
        if add and add.group(2).lower() in columns.get(add.group(1).lower(), set()):
            continue
        if add:
            columns.setdefault(add.group(1).lower(), set()).add(add.group(2).lower())
        piece = stmt.strip()
        if piece:
            kept.append(piece)
    return ";\n\n".join(kept) + ";\n"


def convert_values_ctor(sql: str) -> str:
    def repl(m: re.Match) -> str:
        body = m.group("body").strip()
        alias = m.group("alias")
        cols = [c.strip() for c in m.group("cols").split(",")]
        rows = split_value_rows(body)
        selects = []
        for i, row in enumerate(rows):
            vals = split_csv(row.strip().strip("()"))
            if i == 0:
                parts = [f"{v} AS {c}" for v, c in zip(vals, cols)]
            else:
                parts = vals
            selects.append("SELECT " + ", ".join(parts))
        inner = "\n\tUNION ALL\n\t".join(selects)
        return f"FROM (\n\t{inner}\n) {alias}"

    return VALUES_RE.sub(repl, sql)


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


def wrap_self_ref_subqueries(sql: str) -> str:
    """MySQL 不允许 UPDATE/DELETE 的标量子查询直接引用目标表（ERROR 1093），包一层派生表。"""
    out: list[str] = []
    for stmt in re.split(r";\s*\n", sql):
        m = re.search(r"\b(UPDATE|DELETE\s+FROM)\s+(\w+)\b", stmt, re.I)
        if m:
            tbl = m.group(2)
            # 替换 (SELECT <col> FROM <tbl> ...) 为 (SELECT _v FROM (SELECT <col> AS _v FROM <tbl> ...) _self)
            pat = re.compile(
                rf"\(\s*SELECT\s+(\w+)\s+FROM\s+{re.escape(tbl)}\b([^()]+)\)",
                re.I,
            )
            stmt = pat.sub(
                rf"(SELECT _v FROM (SELECT \1 AS _v FROM {tbl}\2) _self)",
                stmt,
            )
        piece = stmt.strip()
        if piece:
            out.append(piece)
    return ";\n\n".join(out) + ";\n"


def convert(sql: str) -> str:
    sql = replace_do_blocks(sql)
    sql = strip_comments_on(sql)
    sql = convert_values_ctor(sql)
    sql = convert_on_conflict(sql)
    sql = convert_indexes_and_alters(sql)
    sql = convert_types(sql)
    sql = name_inline_unique_and_engine(sql)
    sql = quote_reserved_columns(sql)
    sql = rewrite_drop_index_with_table(sql)
    sql = skip_existing_columns(sql)
    sql = wrap_self_ref_subqueries(sql)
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
