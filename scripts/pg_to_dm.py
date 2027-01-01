#!/usr/bin/env python3
"""Convert PostgreSQL Flyway scripts to Dameng (Oracle-family) syntax."""
from __future__ import annotations

import re
import sys
from pathlib import Path

try:
    from scripts.pg_sql import SQL_NON_CODE, rewrite_partial_indexes
except ModuleNotFoundError as exc:
    if exc.name not in {"scripts", "scripts.pg_sql"}:
        raise
    # 独立脚本或按文件路径加载时，仅在导入期间加入同级目录。
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    try:
        from pg_sql import SQL_NON_CODE, rewrite_partial_indexes
    finally:
        sys.path.pop(0)

_DB = Path(__file__).resolve().parents[1] / "mugsun-boot-core/src/main/resources/db"
SRC = _DB / "migration"
DST = _DB / "migration-dm"

HEADER = (
    "-- 由 scripts/pg_to_dm.py 从 db/migration 转换（达梦 Oracle 系）。\n"
    "-- 不引用 pg_catalog / ON CONFLICT / 部分索引 / VALUES 行构造器。\n\n"
)

# 自动转换覆盖不了的语法要手工改达梦脚本，改完在文件里留这行标记，本脚本再跑就不会覆盖。
MANUAL_MARK = "pg2dm: manual"

VALUES_RE = re.compile(
    r"FROM\s*\(\s*VALUES\s*(?P<body>.*?)\s*\)\s*AS\s+(?P<alias>\w+)\s*\((?P<cols>[^)]+)\)",
    re.IGNORECASE | re.DOTALL,
)


def convert_types(sql: str) -> str:
    # 例如 "text" 是列名，'TRUE' 是谓词里的字符串，两者都不能当作类型或布尔值替换。
    parts = SQL_NON_CODE.split(sql)
    parts[::2] = [_convert_type_tokens(part) for part in parts[::2]]
    return "".join(parts)


def _convert_type_tokens(sql: str) -> str:
    sql = re.sub(r"\bbpchar\s*\(", "CHAR(", sql, flags=re.I)
    sql = re.sub(r"\bbytea\b", "BLOB", sql, flags=re.I)
    sql = re.sub(r"\bjsonb?\b", "CLOB", sql, flags=re.I)
    sql = re.sub(r"\btext\b", "CLOB", sql, flags=re.I)
    sql = re.sub(r"\btimestamptz\b", "TIMESTAMP", sql, flags=re.I)
    sql = re.sub(r"\btimestamp\b", "TIMESTAMP", sql, flags=re.I)
    sql = re.sub(r"\bdouble precision\b", "BINARY_DOUBLE", sql, flags=re.I)
    sql = re.sub(r"\bfloat8\b", "BINARY_DOUBLE", sql, flags=re.I)
    sql = re.sub(r"\bbigserial\b", "BIGINT IDENTITY", sql, flags=re.I)
    sql = re.sub(r"\bserial\b", "INT IDENTITY", sql, flags=re.I)
    sql = re.sub(r"\bint8\b", "BIGINT", sql, flags=re.I)
    sql = re.sub(r"\bint4\b", "INT", sql, flags=re.I)
    sql = re.sub(r"\bint2\b", "SMALLINT", sql, flags=re.I)
    sql = re.sub(r"\bsmallint\b", "SMALLINT", sql, flags=re.I)
    sql = re.sub(r"\bbigint\b", "BIGINT", sql, flags=re.I)
    sql = re.sub(r"\bboolean\b", "INT", sql, flags=re.I)
    sql = re.sub(r"\bvarchar\s*\(", "VARCHAR(", sql, flags=re.I)
    sql = re.sub(r"::(?:bigint|int|integer|text|varchar)", "", sql, flags=re.I)
    sql = re.sub(r"\bnow\s*\(\s*\)", "SYSDATE", sql, flags=re.I)
    sql = re.sub(r"\bTRUE\b", "1", sql)
    sql = re.sub(r"\bFALSE\b", "0", sql)
    return sql


def reorder_not_null_default(sql: str) -> str:
    return re.sub(
        r"\bNOT\s+NULL\s+DEFAULT\s+([^\s,;]+)",
        r"DEFAULT \1 NOT NULL",
        sql,
        flags=re.I,
    )


def drop_if_not_exists(sql: str) -> str:
    parts = SQL_NON_CODE.split(sql)
    parts[::2] = [_rewrite_ddl_tokens(part) for part in parts[::2]]
    # 索引谓词可能包含字符串或引号标识符，须拼回完整语句后再逐键包 CASE。
    return rewrite_partial_indexes("".join(parts), parenthesize=False)


def _rewrite_ddl_tokens(sql: str) -> str:
    # 只吃掉子句尾部的水平空白。关键字跨行时，原样保留中间的换行。
    sql = re.sub(
        r"\b(?:IF\s+(?:NOT\s+)?EXISTS|USING\s+btree)\b[ \t]*",
        lambda m: re.sub(r"[^\r\n]+", "", m[0]),
        sql,
        flags=re.I,
    )
    sql = re.sub(r"\bCREATE\s+INDEX\s+UNIQUE\b", "CREATE UNIQUE INDEX", sql, flags=re.I)
    sql = re.sub(r"\bALTER\s+TABLE\s+(\S+)\s+ADD\s+COLUMN\s+", r"ALTER TABLE \1 ADD ", sql, flags=re.I)
    return re.sub(
        r"\bALTER\s+TABLE\s+(\S+)\s+ALTER\s+COLUMN\s+(\S+)\s+TYPE\s+([^;]+)",
        r"ALTER TABLE \1 MODIFY \2 \3",
        sql,
        flags=re.I,
    )


def strip_on_conflict(sql: str) -> str:
    """达梦没有 ON CONFLICT。DO NOTHING 用官方 hint，重复键跳过，见达梦社区 IGNORE_ROW_ON_DUPKEY_INDEX。"""

    def nothing(m: re.Match) -> str:
        table, cols = m.group(2), m.group(3)
        hinted = re.sub(
            r"(?i)\bINSERT\s+INTO\b",
            f"INSERT /*+ IGNORE_ROW_ON_DUPKEY_INDEX({table}({cols})) */ INTO",
            m.group(1),
            count=1,
        )
        return hinted

    sql = re.sub(
        r"(INSERT\s+INTO\s+(\w+)\b[^;]*?)\s+ON\s+CONFLICT\s+\(([^)]+)\)\s+DO\s+NOTHING",
        nothing,
        sql,
        flags=re.I,
    )
    sql = re.sub(
        r"\s+ON\s+CONFLICT\s+\([^)]+\)(?:\s+WHERE[^\n]+)?\s+DO\s+UPDATE[\s\S]*?(?=;)",
        "",
        sql,
        flags=re.I,
    )
    return sql


def name_inline_unique(sql: str) -> str:
    """PG 把列上的 UNIQUE 命名为 表_列_key。达梦会改成 CONS*，后面的 DROP CONSTRAINT 对不上。"""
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
    """基线把历史 ALTER 拼进同一个文件。列已经在 CREATE TABLE 里时，再 ADD 会在达梦上报「列已存在」。"""
    columns: dict[str, set[str]] = {}
    kept: list[str] = []
    for stmt in re.split(r";\s*(?:\n|\Z)", sql):
        create = re.search(r"CREATE\s+TABLE\s+(\w+)\s*\((.*)\)", stmt, re.I | re.S)
        if create:
            table = create.group(1).lower()
            cols = columns.setdefault(table, set())
            for line in create.group(2).splitlines():
                name = re.match(r"\s*(\w+)\s+", line)
                if name and name.group(1).upper() not in {"CONSTRAINT", "PRIMARY", "UNIQUE", "CHECK", "FOREIGN"}:
                    cols.add(name.group(1).lower())
        add = re.search(r"ALTER\s+TABLE\s+(\w+)\s+ADD\s+(?:COLUMN\s+)?(\w+)\s+", stmt, re.I)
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
            selects.append("SELECT " + ", ".join(parts) + " FROM DUAL")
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


def quote_flow_user_type(sql: str) -> str:
    """仅针对第三方 Warm-Flow 表 flow_user 的 type 列包大写双引号，避免误伤自有业务表。"""
    def _repl_block(m: re.Match) -> str:
        body = re.sub(r"(?m)^(\s+)type(\s+)", r'\1"TYPE"\2', m.group(2))
        return m.group(1) + body + m.group(3)

    sql = re.sub(
        r"(CREATE\s+TABLE\s+flow_user\s*\()(.*?)(\n\);)",
        _repl_block,
        sql,
        flags=re.I | re.S,
    )
    sql = re.sub(r"\(processed_by,\s*type\)", '(processed_by, "TYPE")', sql)
    return sql


def convert(sql: str) -> str:
    sql = sql.removeprefix(HEADER)
    sql = re.sub(r"DO\s+\$\$.*?END\s+\$\$\s*;",
                 "-- skipped PostgreSQL DO block (达梦用 Java/应用层回填)\n",
                 sql, flags=re.I | re.S)
    sql = convert_values_ctor(sql)
    sql = strip_on_conflict(sql)
    sql = drop_if_not_exists(sql)
    sql = convert_types(sql)
    sql = reorder_not_null_default(sql)
    sql = name_inline_unique(sql)
    sql = skip_existing_columns(sql)
    # 第三方 Warm-Flow flow_user.type 与 Flex DmDialect 大写双引号口径对齐
    sql = quote_flow_user_type(sql)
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
        out.write_text(convert(p.read_text()), encoding="utf-8")
        print("WROTE", out.name)
    print("DONE", len(list(DST.glob("V*.sql"))), "KEPT", kept)


if __name__ == "__main__":
    main()
