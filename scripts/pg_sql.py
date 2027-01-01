"""达梦和 openGauss-lite 转换器共用的 SQL 分词与部分索引改写。"""
from __future__ import annotations

import re


_QUOTED_IDENT = r'"(?:[^"]|"")*"'
_IDENT = rf'(?:{_QUOTED_IDENT}|[\w$]+)'
_NAME = rf'{_IDENT}(?:\.{_IDENT})*'
_QUOTED = rf"'(?:[^']|'')*'|{_QUOTED_IDENT}"
_BLOCK_COMMENT = r"/\*(?:[^*]|\*(?!/))*\*/"
_COMMENT = rf"--[^\r\n]*|{_BLOCK_COMMENT}"
# split 时保留分隔符，奇数项为字符串、引号标识符或注释。
SQL_NON_CODE = re.compile(rf"({_QUOTED}|{_COMMENT})", re.S)
# 跳过注释和引号内的示例 SQL，索引头只匹配到键列表的左括号。
_GAP = rf"(?:\s|{_BLOCK_COMMENT})"
_INDEX = re.compile(
    rf"{_QUOTED}|{_COMMENT}|"
    rf"(?P<head>\bCREATE{_GAP}+(?P<unique>UNIQUE{_GAP}+)?INDEX{_GAP}+"
    rf"(?:IF{_GAP}+NOT{_GAP}+EXISTS{_GAP}+)?{_NAME}{_GAP}+ON{_GAP}+{_NAME})"
    rf"(?P<method>{_GAP}+USING{_GAP}+btree)?(?P<gap>{_GAP}*)\(",
    re.I | re.S,
)
_TOKEN = re.compile(rf"""{_QUOTED}|{_COMMENT}|\s+|[^\s'"(),;/\-]+|.""", re.S)
_ORDER = re.compile(
    r"\s+(?:(?:ASC|DESC)(?:\s+NULLS\s+(?:FIRST|LAST))?|NULLS\s+(?:FIRST|LAST))$", re.I
)


def _read_partial_index(sql: str, start: int) -> tuple[list[str], str, str, int] | None:
    """只在键列表最外层按逗号切分，保留引号内的空白、括号和分号。"""
    keys: list[str] = []
    comments: list[str] = []
    buf: list[str] = []
    depth = 1
    for match in _TOKEN.finditer(sql, start):
        token = match[0]
        if token == ";":
            where = re.fullmatch(r"WHERE\b\s*(.+)", "".join(buf).strip(), re.I | re.S)
            if depth == 0 and where:
                return keys, where[1], "".join(comments), match.end()
            break
        if token.startswith(("--", "/*")):
            # 统一放回键列表开头，避免复制谓词时重复注释，行注释必须换行。
            comments.append(token + ("\n" if token.startswith("--") else " "))
            token = " "
        if token.isspace():
            if buf and buf[-1] != " ":
                buf.append(" ")
            continue
        if depth == 1 and token in (",", ")"):
            keys.append("".join(buf).strip())
            buf.clear()
            if token == ")":
                depth = 0
            continue
        if depth:
            if token == "(":
                depth += 1
            elif token == ")":
                depth -= 1
        buf.append(token)
    return None


def _conditional_key(key: str, predicate: str, parenthesize: bool) -> str:
    order = _ORDER.search(key)
    expr = key[:order.start()] if order else key
    case = f"CASE WHEN {predicate} THEN {expr} END"
    if parenthesize:
        case = f"({case})"
    return case + (order[0] if order else "")


def rewrite_partial_indexes(sql: str, *, parenthesize: bool) -> str:
    """普通索引去掉 WHERE。唯一索引的每个键都要包 CASE，使不匹配行的整组键为 NULL。"""
    out: list[str] = []
    cursor = 0
    for match in _INDEX.finditer(sql):
        if not match["head"] or match.start() < cursor:
            continue
        partial = _read_partial_index(sql, match.end())
        if partial is None:
            continue
        keys, predicate, comments, end = partial
        if match["unique"]:
            keys = [_conditional_key(key, predicate, parenthesize) for key in keys]
        out.append(sql[cursor:match.start()])
        # 省略默认的 USING btree，但保留表名与键列表之间的块注释。
        notes = "".join(f" {note}" for note in re.findall(_BLOCK_COMMENT, match["method"] or ""))
        gap = match["gap"] or " "
        out.append(f"{match['head']}{notes}{gap}({comments}{', '.join(keys)});")
        cursor = end
    out.append(sql[cursor:])
    return "".join(out)
