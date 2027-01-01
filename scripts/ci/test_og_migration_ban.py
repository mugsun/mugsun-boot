"""openGauss 迁移守卫：og 目录禁止 ADD COLUMN IF NOT EXISTS；转换器须改成 DO 块；lite 替代脚本存在。"""
from __future__ import annotations

import re
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
if not __package__:
    sys.path.insert(0, str(ROOT))
from scripts import pg_to_opengauss

OG_DIR = ROOT / "mugsun-boot-core/src/main/resources/db/migration-og"
LITE = ROOT / "scripts/og/V8_oper_log_chain_guard_lite.sql"
BANNED = re.compile(r"(?i)ADD\s+COLUMN\s+IF\s+NOT\s+EXISTS")

def sql_without_line_comments(text: str) -> str:
    """去掉 -- 行注释后再扫，避免说明文字误伤。"""
    return "\n".join(line.split("--", 1)[0] for line in text.splitlines())


class OgPartialIndexTest(unittest.TestCase):
    def test_standalone_cli(self):
        with tempfile.TemporaryDirectory() as tmp:
            src, dst = Path(tmp) / "a.sql", Path(tmp) / "b.sql"
            src.write_text("CREATE UNIQUE INDEX i ON t (a) WHERE a = 0;", encoding="utf-8")
            result = subprocess.run(
                [sys.executable, "-I", ROOT / "scripts/pg_to_opengauss.py", src, dst],
                cwd=tmp, text=True, capture_output=True,
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(dst.read_text(encoding="utf-8"),
                             "CREATE UNIQUE INDEX i ON t ((CASE WHEN a = 0 THEN a END));")

    def assertConversion(self, source, expected):
        out = pg_to_opengauss.convert(source)
        self.assertEqual(out, expected)
        self.assertEqual(pg_to_opengauss.convert(out), out)

    def test_block_comments_in_index_header(self):
        for head, expected in (
            ("CREATE UNIQUE /* c */ INDEX i ON t", "CREATE UNIQUE /* c */ INDEX i ON t"),
            ("CREATE UNIQUE INDEX i ON t /* c */ USING btree", "CREATE UNIQUE INDEX i ON t /* c */"),
        ):
            with self.subTest(head=head):
                self.assertConversion(
                    head + " (a) WHERE is_deleted = 0;",
                    expected + " ((CASE WHEN is_deleted = 0 THEN a END));",
                )

    def test_live_unique_single_and_composite(self):
        self.assertConversion(
            "CREATE UNIQUE INDEX i ON t (a) WHERE is_deleted = 0;",
            "CREATE UNIQUE INDEX i ON t ((CASE WHEN is_deleted = 0 THEN a END));",
        )
        self.assertConversion(
            "CREATE UNIQUE INDEX i ON t (a, b) WHERE is_deleted = 0;",
            "CREATE UNIQUE INDEX i ON t ((CASE WHEN is_deleted = 0 THEN a END), "
            "(CASE WHEN is_deleted = 0 THEN b END));",
        )

    def test_multiline_phone_predicate_applies_to_each_key(self):
        self.assertConversion(
            "CREATE UNIQUE INDEX IF NOT EXISTS i ON t (\n a, phone\n)\n"
            "WHERE is_deleted = 0\n  AND phone IS NOT NULL\n  AND phone <> '';",
            "CREATE UNIQUE INDEX IF NOT EXISTS i ON t ("
            "(CASE WHEN is_deleted = 0 AND phone IS NOT NULL AND phone <> '' THEN a END), "
            "(CASE WHEN is_deleted = 0 AND phone IS NOT NULL AND phone <> '' THEN phone END));",
        )

    def test_not_null_preserves_unique(self):
        self.assertConversion(
            "CREATE UNIQUE INDEX i ON t (a) WHERE a IS NOT NULL;",
            "CREATE UNIQUE INDEX i ON t ((CASE WHEN a IS NOT NULL THEN a END));",
        )

    def test_plain_index_only_drops_predicate(self):
        self.assertConversion(
            "CREATE INDEX i ON t (lower(a), b DESC) WHERE a IS NOT NULL\n AND b = 0;",
            "CREATE INDEX i ON t (lower(a), b DESC);",
        )

    def test_btree_expressions_and_sort_modifiers(self):
        self.assertConversion(
            'CREATE UNIQUE INDEX i ON t USING btree (lower(coalesce("a,b", b)) DESC '
            'NULLS LAST, "c" ASC, d NULLS FIRST) WHERE b = 0;',
            'CREATE UNIQUE INDEX i ON t ((CASE WHEN b = 0 THEN lower(coalesce("a,b", b)) END) DESC NULLS LAST, '
            '(CASE WHEN b = 0 THEN "c" END) ASC, (CASE WHEN b = 0 THEN d END) NULLS FIRST);',
        )

    def test_add_column_example_in_comment_does_not_block_conversion(self):
        comment = "-- ADD COLUMN IF NOT EXISTS\n"
        self.assertConversion(
            comment + "CREATE UNIQUE INDEX i ON t (a) WHERE b = 0;",
            comment + "CREATE UNIQUE INDEX i ON t ((CASE WHEN b = 0 THEN a END));",
        )

    def test_quoted_predicate_and_adjacent_full_index(self):
        self.assertConversion(
            "CREATE UNIQUE INDEX i ON t (a) WHERE b = 'v;  1''s';\n\n"
            "CREATE UNIQUE INDEX j ON t (b);",
            "CREATE UNIQUE INDEX i ON t ((CASE WHEN b = 'v;  1''s' THEN a END));\n\n"
            "CREATE UNIQUE INDEX j ON t (b);",
        )


class OgMigrationBanTest(unittest.TestCase):
    def test_migration_og_has_no_add_column_if_not_exists(self):
        self.assertTrue(OG_DIR.is_dir(), OG_DIR)
        hits = []
        for p in sorted(OG_DIR.glob("*.sql")):
            text = sql_without_line_comments(p.read_text(encoding="utf-8"))
            if BANNED.search(text):
                hits.append(p.name)
        self.assertEqual(hits, [], f"og 脚本含禁止语法: {hits}")

    def test_lite_v8_script_exists_and_uses_do_block(self):
        self.assertTrue(LITE.is_file(), LITE)
        text = LITE.read_text(encoding="utf-8")
        self.assertIsNone(BANNED.search(sql_without_line_comments(text)))
        self.assertIn("information_schema.columns", text)
        self.assertIn("chain_prev", text)
        self.assertIn("sys_oper_log_chain", text)

    def test_converter_rewrites_add_column_if_not_exists_to_do(self):
        out = pg_to_opengauss.convert(
            "ALTER TABLE sys_oper_log ADD COLUMN IF NOT EXISTS chain_prev VARCHAR(64);\n"
        )
        self.assertIsNone(BANNED.search(out))
        self.assertIn("information_schema.columns", out)
        self.assertIn("ADD COLUMN chain_prev VARCHAR(64)", out)
        self.assertIn("DO $$", out)

    def test_converter_drops_add_when_column_in_create_table(self):
        src = (
            "CREATE TABLE IF NOT EXISTS t (\n"
            "\tid INT PRIMARY KEY,\n"
            "\tname VARCHAR(64)\n"
            ");\n"
            "ALTER TABLE t ADD COLUMN IF NOT EXISTS name VARCHAR(64);\n"
        )
        out = pg_to_opengauss.convert(src)
        self.assertNotIn("ADD COLUMN", out)
        self.assertIsNone(BANNED.search(out))


if __name__ == "__main__":
    unittest.main()
