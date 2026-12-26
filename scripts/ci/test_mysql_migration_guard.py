"""MySQL 8 迁移守卫：校验 migration-mysql 与 PG 版本号同号、无 PG 专属残留且未污染字符串字面量。"""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PG_DIR = ROOT / "mugsun-boot-core/src/main/resources/db/migration"
MYSQL_DIR = ROOT / "mugsun-boot-core/src/main/resources/db/migration-mysql"


class MysqlMigrationGuardTest(unittest.TestCase):
    def test_same_version_files_as_pg(self):
        pg_files = sorted(p.name for p in PG_DIR.glob("V*.sql"))
        mysql_files = sorted(p.name for p in MYSQL_DIR.glob("V*.sql"))
        self.assertEqual(pg_files, mysql_files)

    def test_no_pg_only_syntax_or_corrupted_literals(self):
        for sql_file in sorted(MYSQL_DIR.glob("V*.sql")):
            raw = sql_file.read_text(encoding="utf-8")
            # 去掉注释行
            code_lines = [l for l in raw.splitlines() if not l.lstrip().startswith("--")]
            code = "\n".join(code_lines)
            self.assertNotRegex(code, r"(?i)\bON\s+CONFLICT\b", f"{sql_file.name} 残留 ON CONFLICT")
            self.assertNotRegex(code, r"(?i)CREATE\s+(?:UNIQUE\s+)?INDEX\s+IF\s+NOT\s+EXISTS", f"{sql_file.name} 残留 INDEX IF NOT EXISTS")
            self.assertNotRegex(code, r"(?i)WHERE\s+is_deleted\s*=\s*0\s*;\s*$", f"{sql_file.name} 残留 PG 部分索引 WHERE")
            # 检查单引号字面量未被类型替换污染（例如 '/system/serial-number' 变成 AUTO_INCREMENT）
            for m in re.finditer(r"'(?:''|[^'])*'", code):
                lit = m.group(0)
                self.assertNotIn("INT AUTO_INCREMENT", lit, f"{sql_file.name} 字符串被污染: {lit}")
                self.assertNotIn("BIGINT AUTO_INCREMENT", lit, f"{sql_file.name} 字符串被污染: {lit}")
                self.assertNotIn("TINYINT(1)", lit, f"{sql_file.name} 字符串被污染: {lit}")


if __name__ == "__main__":
    unittest.main()
