#!/usr/bin/env python3
"""scripts/customize.py 单元测试（仅用 Python 标准库 unittest）。"""

from __future__ import annotations

import contextlib
import io
import os
import re
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import customize  # noqa: E402


class ValidationTests(unittest.TestCase):
    def test_validate_group_id_accepts_valid_coordinates(self) -> None:
        self.assertEqual(customize.validate_group_id("com.acme.erp"), "com.acme.erp")
        self.assertEqual(customize.validate_group_id("io.my-org.ops_core"), "io.my-org.ops_core")

    def test_validate_group_id_rejects_invalid_coordinates(self) -> None:
        for bad in ("", "acme", "Com.Acme", "com..acme", "com.acme-.erp", "com.my--org.erp", "1com.acme"):
            with self.subTest(group_id=bad):
                with self.assertRaises(ValueError):
                    customize.validate_group_id(bad)

    def test_validate_artifact_id(self) -> None:
        self.assertEqual(customize.validate_artifact_id("acme-erp"), "acme-erp")
        self.assertEqual(customize.validate_artifact_id("ops2"), "ops2")
        for bad in ("", "Acme", "1acme", "acme_erp", "acme--erp", "acme-", "a" * 51):
            with self.subTest(artifact_id=bad):
                with self.assertRaises(ValueError):
                    customize.validate_artifact_id(bad)

    def test_validate_package_and_normalization(self) -> None:
        self.assertEqual(customize.validate_package("com.acme.erp"), "com.acme.erp")
        self.assertEqual(customize.normalize_package_from_group_id("com.my-corp.erp"), "com.my_corp.erp")
        self.assertEqual(customize.normalize_package_from_group_id("com.acme.default"), "com.acme._default")

        for bad in (
            "",
            "acme",
            "com.Acme.erp",
            "com.acme-erp",
            "com.acme.class",
            "com.default.erp",
            "com.acme.record",
            "com.mugsun.core",
            "com.mugsun.core.demo",
        ):
            with self.subTest(package=bad):
                with self.assertRaises(ValueError):
                    customize.validate_package(bad)

    def test_parse_modules(self) -> None:
        self.assertEqual(customize.parse_modules("all"), ("gis", "track", "ai"))
        self.assertEqual(customize.parse_modules("none"), ())
        self.assertEqual(customize.parse_modules(""), ())
        self.assertEqual(customize.parse_modules("ai"), ("ai",))
        self.assertEqual(customize.parse_modules("ai,gis,core,server"), ("gis", "ai"))
        for bad in ("unknown", "none,ai", "all,gis"):
            with self.subTest(modules=bad):
                with self.assertRaises(ValueError):
                    customize.parse_modules(bad)

    def test_validate_db(self) -> None:
        for ok in ("all", "postgresql", "mysql", "dameng", "opengauss", "oracle", "sqlserver"):
            self.assertEqual(customize.validate_db(ok), ok)
        for bad in ("sqlite", "mariadb", "pg"):
            with self.subTest(db=bad):
                with self.assertRaises(ValueError):
                    customize.validate_db(bad)

    def test_refuses_non_empty_output_without_force_and_in_source_output(self) -> None:
        with tempfile.TemporaryDirectory(prefix="mugsun-cust-val-") as tmp:
            out = Path(tmp) / "nonempty"
            out.mkdir()
            (out / "existing.txt").write_text("keep", encoding="utf-8")

            with self.assertRaises(ValueError):
                customize.validate_output_dir(REPO_ROOT, out, force=False, dry_run=False)

            # --force 允许覆盖
            self.assertEqual(
                customize.validate_output_dir(REPO_ROOT, out, force=True, dry_run=False),
                out.resolve(),
            )
            # 输出目录不能落在源仓库内
            with self.assertRaises(ValueError):
                customize.validate_output_dir(REPO_ROOT, REPO_ROOT / "sub", force=True, dry_run=False)
            # 非 dry-run 时缺失 --output 报错
            with self.assertRaises(ValueError):
                customize.validate_output_dir(REPO_ROOT, None, force=False, dry_run=False)


class CliAndGenerationTests(unittest.TestCase):
    def _run_cli(self, argv: list[str]) -> tuple[int, str, str]:
        out_buf = io.StringIO()
        err_buf = io.StringIO()
        with contextlib.redirect_stdout(out_buf), contextlib.redirect_stderr(err_buf):
            code = customize.main(argv)
        return code, out_buf.getvalue(), err_buf.getvalue()

    def test_cli_validation_error_returns_exit_code_2(self) -> None:
        code, _, err = self._run_cli(["--group-id", "bad", "--artifact-id", "acme", "--dry-run"])
        self.assertEqual(code, 2)
        self.assertIn("参数错误", err)

    def test_dry_run_writes_nothing_and_reports_plan(self) -> None:
        with tempfile.TemporaryDirectory(prefix="mugsun-cust-dry-") as tmp:
            target = Path(tmp) / "would-not-exist"
            code, out, err = self._run_cli([
                "--source", str(REPO_ROOT),
                "--group-id", "com.acme.erp",
                "--artifact-id", "acme-erp",
                "--name", "Acme ERP",
                "--package", "com.acme.erp",
                "--modules", "ai",
                "--db", "postgresql",
                "--output", str(target),
                "--dry-run",
            ])
            self.assertEqual(code, 0, msg=err)
            self.assertFalse(target.exists(), "--dry-run 不得创建输出目录")
            self.assertIn("DRY-RUN", out)
            self.assertIn("com.acme.erp:acme-erp", out)
            self.assertIn("acme-erp-core, acme-erp-ai, acme-erp-server", out)
            self.assertIn("mugsun-boot-gis, mugsun-boot-track", out)

    def test_interactive_mode_dry_run(self) -> None:
        answers = iter(["com.acme.erp", "acme-erp", "Acme ERP", "com.acme.erp", "ai", "postgresql"])
        with mock.patch("builtins.input", side_effect=lambda _prompt: next(answers)):
            code, out, err = self._run_cli(["--source", str(REPO_ROOT), "--interactive", "--dry-run"])
        self.assertEqual(code, 0, msg=err)
        self.assertIn("DRY-RUN", out)
        self.assertIn("com.acme.erp", out)

    def test_generate_ai_only_postgresql_preserves_bom_and_rewrites_cleanly(self) -> None:
        with tempfile.TemporaryDirectory(prefix="mugsun-cust-acme-") as tmp:
            out_dir = Path(tmp) / "acme-erp"
            code, stdout, stderr = self._run_cli([
                "--source", str(REPO_ROOT),
                "--group-id", "com.acme.erp",
                "--artifact-id", "acme-erp",
                "--name", "Acme ERP",
                "--package", "com.acme.erp",
                "--modules", "ai",
                "--db", "postgresql",
                "--output", str(out_dir),
            ])
            self.assertEqual(code, 0, msg=stderr)
            self.assertIn("DONE", stdout)

            # 1) 跳过构建产物与敏感本地配置
            self.assertFalse((out_dir / ".git").exists())
            self.assertFalse((out_dir / "target").exists())
            self.assertFalse((out_dir / "config/application-local.yml").exists())
            self.assertTrue((out_dir / "config/application-local.yml.example").is_file())

            # 2) 模块目录重命名与裁剪
            self.assertTrue((out_dir / "acme-erp-core/pom.xml").is_file())
            self.assertTrue((out_dir / "acme-erp-ai/pom.xml").is_file())
            self.assertTrue((out_dir / "acme-erp-server/pom.xml").is_file())
            for removed in ("mugsun-boot-core", "mugsun-boot-gis", "mugsun-boot-track", "acme-erp-gis", "acme-erp-track"):
                self.assertFalse((out_dir / removed).exists(), f"{removed} 不应存在")

            # 3) 根 POM：重写项目坐标，严格保留上游 com.mugsun:mugsun-bom 与 Spring Boot Parent
            source_root_pom = (REPO_ROOT / "pom.xml").read_text(encoding="utf-8")
            mugsun_ver_match = re.search(r"<mugsun\.version>([^<]+)</mugsun\.version>", source_root_pom)
            self.assertIsNotNone(mugsun_ver_match, "源根 POM 缺少 <mugsun.version>")
            expected_mugsun_version = mugsun_ver_match.group(1)

            root_pom = (out_dir / "pom.xml").read_text(encoding="utf-8")
            self.assertIn("<groupId>org.springframework.boot</groupId>", root_pom)
            self.assertIn("<groupId>com.acme.erp</groupId>", root_pom)
            self.assertIn("<artifactId>acme-erp</artifactId>", root_pom)
            self.assertIn("<name>Acme ERP</name>", root_pom)
            self.assertIn("<module>acme-erp-core</module>", root_pom)
            self.assertIn("<module>acme-erp-ai</module>", root_pom)
            self.assertIn("<module>acme-erp-server</module>", root_pom)
            self.assertNotIn("mugsun-boot-gis", root_pom)
            self.assertNotIn("mugsun-boot-track", root_pom)
            self.assertRegex(
                root_pom,
                r"<groupId>com\.mugsun</groupId>\s*<artifactId>mugsun-bom</artifactId>\s*<version>\$\{mugsun\.version\}</version>",
            )
            self.assertIn(f"<mugsun.version>{expected_mugsun_version}</mugsun.version>", root_pom)
            self.assertIn("<exclude>com.mugsun:mugsun-starter-xss</exclude>", root_pom)

            # 4) core POM：完整保留上游 com.mugsun:mugsun-starter-* 依赖
            core_pom = (out_dir / "acme-erp-core/pom.xml").read_text(encoding="utf-8")
            self.assertIn("<groupId>com.acme.erp</groupId>", core_pom)
            self.assertIn("<artifactId>acme-erp-core</artifactId>", core_pom)
            self.assertRegex(
                core_pom,
                r"<groupId>com\.mugsun</groupId>\s*<artifactId>mugsun-starter-web</artifactId>",
            )
            self.assertRegex(
                core_pom,
                r"<groupId>com\.mugsun</groupId>\s*<artifactId>mugsun-starter-mybatis</artifactId>",
            )
            self.assertRegex(
                core_pom,
                r"<groupId>com\.mugsun</groupId>\s*<artifactId>mugsun-starter-datasource</artifactId>",
            )

            # 5) server POM：finalName、mainClass、profile 裁剪
            server_pom = (out_dir / "acme-erp-server/pom.xml").read_text(encoding="utf-8")
            self.assertIn("<finalName>acme-erp</finalName>", server_pom)
            self.assertIn("<mainClass>com.acme.erp.MugsunApplication</mainClass>", server_pom)
            self.assertIn("<artifactId>acme-erp-ai</artifactId>", server_pom)
            self.assertNotIn("<id>gis-only</id>", server_pom)
            self.assertNotIn("<id>track-only</id>", server_pom)
            self.assertIn("<id>ai-only</id>", server_pom)
            self.assertNotIn("<id>demo-accounts-it</id>", server_pom)

            # 6) Java 源码路径迁移、启动类与 Spring 自动装配清单
            app_java = out_dir / "acme-erp-core/src/main/java/com/acme/erp/MugsunApplication.java"
            self.assertTrue(app_java.is_file())
            self.assertFalse((out_dir / "acme-erp-core/src/main/java/com/mugsun/boot").exists())
            app_src = app_java.read_text(encoding="utf-8")
            self.assertIn("package com.acme.erp;", app_src)
            self.assertIn('basePackages = "com.acme.erp"', app_src)
            self.assertIn('@MapperScan("com.acme.erp.**.mapper")', app_src)
            self.assertIn(r'pattern = "com\\.acme\\.erp\\.ai\\..*"', app_src)
            self.assertNotIn("gis", app_src.split("@ComponentScan", 1)[1])

            ai_imports = (
                out_dir
                / "acme-erp-ai/src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports"
            ).read_text(encoding="utf-8")
            self.assertEqual(ai_imports.strip(), "com.acme.erp.ai.AiAutoConfiguration")

            spring_factories = (
                out_dir / "acme-erp-core/src/main/resources/META-INF/spring.factories"
            ).read_text(encoding="utf-8")
            self.assertIn("com.acme.erp.config.RedisDevFallbackEnvironmentPostProcessor", spring_factories)
            self.assertNotIn("com.mugsun.boot", spring_factories)

            logback = (out_dir / "acme-erp-core/src/main/resources/logback-spring.xml").read_text(encoding="utf-8")
            self.assertIn('defaultValue="acme-erp"', logback)
            self.assertIn('class="com.acme.erp.common.logging.MugsunConsoleLogEncoder"', logback)

            # 7) application.yml 与方言目录裁剪
            app_yml = (out_dir / "acme-erp-core/src/main/resources/application.yml").read_text(encoding="utf-8")
            self.assertIn("name: acme-erp", app_yml)
            self.assertIn("optional:classpath:mugsun-module-ai.yml", app_yml)
            self.assertNotIn("mugsun-module-gis.yml", app_yml)
            self.assertNotIn("mugsun-module-track.yml", app_yml)
            self.assertIn("locations: classpath:db/migration\n", app_yml)

            db_dir = out_dir / "acme-erp-core/src/main/resources/db"
            self.assertEqual(sorted(p.name for p in db_dir.iterdir() if p.is_dir()), ["migration"])

            # 8) Dockerfile 与 Helm Chart 重写
            dockerfile = (out_dir / "Dockerfile").read_text(encoding="utf-8")
            self.assertIn("COPY acme-erp/acme-erp-core/ acme-erp-core/", dockerfile)
            self.assertIn("COPY acme-erp/acme-erp-ai/ acme-erp-ai/", dockerfile)
            self.assertNotIn("gis", dockerfile)
            self.assertNotIn("track", dockerfile)
            self.assertIn('ARG MUGSUN_DB_PROFILES="full"', dockerfile)
            self.assertIn("/build/acme-erp-server/target/acme-erp.jar", dockerfile)

            chart_yaml = (out_dir / "deploy/k8s/helm/acme-erp/Chart.yaml").read_text(encoding="utf-8")
            self.assertIn("name: acme-erp", chart_yaml)
            self.assertIn("Acme ERP", chart_yaml)

            # 9) 确认所有 .java 文件中无残留 com.mugsun.boot
            for java_file in out_dir.rglob("*.java"):
                content = java_file.read_text(encoding="utf-8")
                self.assertNotIn("com.mugsun.boot", content, f"{java_file} 仍残留 com.mugsun.boot")

            # 10) 确认保留脚本可执行权限
            self.assertTrue(os.access(out_dir / "mvnw", os.X_OK))

    def test_generate_none_modules_mysql_defaults_and_force_overwrite(self) -> None:
        with tempfile.TemporaryDirectory(prefix="mugsun-cust-ops-") as tmp:
            out_dir = Path(tmp) / "ops-platform"
            out_dir.mkdir()
            (out_dir / "stale.txt").write_text("old", encoding="utf-8")

            # 未加 --force 拒绝覆盖
            code_fail, _, _ = self._run_cli([
                "--source", str(REPO_ROOT),
                "--group-id", "io.demo.ops",
                "--artifact-id", "ops-platform",
                "--modules", "none",
                "--db", "mysql",
                "--output", str(out_dir),
            ])
            self.assertEqual(code_fail, 2)

            # 加 --force 成功覆盖且清空旧文件
            code, _, stderr = self._run_cli([
                "--source", str(REPO_ROOT),
                "--group-id", "io.demo.ops",
                "--artifact-id", "ops-platform",
                "--modules", "none",
                "--db", "mysql",
                "--output", str(out_dir),
                "--force",
            ])
            self.assertEqual(code, 0, msg=stderr)
            self.assertFalse((out_dir / "stale.txt").exists())

            # 仅保留 core 与 server
            self.assertTrue((out_dir / "ops-platform-core").is_dir())
            self.assertTrue((out_dir / "ops-platform-server").is_dir())
            for mod in ("gis", "track", "ai"):
                self.assertFalse((out_dir / f"ops-platform-{mod}").exists())

            # MySQL 方言配置与自动激活 profile
            app_yml = (out_dir / "ops-platform-core/src/main/resources/application.yml").read_text(encoding="utf-8")
            self.assertIn("locations: classpath:db/migration-mysql", app_yml)
            self.assertIn("jdbc:mysql://", app_yml)

            db_dir = out_dir / "ops-platform-core/src/main/resources/db"
            self.assertEqual(sorted(p.name for p in db_dir.iterdir() if p.is_dir()), ["migration-mysql"])

            server_pom = (out_dir / "ops-platform-server/pom.xml").read_text(encoding="utf-8")
            self.assertNotIn("<id>ai-disabled-it</id>", server_pom)
            self.assertNotIn("<id>demo-accounts-it</id>", server_pom)
            self.assertRegex(
                server_pom,
                r"<id>mysql</id>\s*<activation>\s*<property>\s*<name>!mugsun\.db\.custom</name>",
            )

            # TomcatSwallowSizeTest 已解除对 track 模块测试基类的依赖
            tomcat_test = (
                out_dir / "ops-platform-server/src/test/java/io/demo/ops/config/TomcatSwallowSizeTest.java"
            ).read_text(encoding="utf-8")
            self.assertIn("extends AbstractIntegrationTest", tomcat_test)
            self.assertNotIn("AbstractTrackIntegrationTest", tomcat_test)

    def test_generate_gis_track_all_dialects(self) -> None:
        with tempfile.TemporaryDirectory(prefix="mugsun-cust-geo-") as tmp:
            out_dir = Path(tmp) / "geo-suite"
            code, _, stderr = self._run_cli([
                "--source", str(REPO_ROOT),
                "--group-id", "org.example.geo",
                "--artifact-id", "geo-suite",
                "--modules", "gis,track",
                "--db", "all",
                "--output", str(out_dir),
            ])
            self.assertEqual(code, 0, msg=stderr)
            self.assertTrue((out_dir / "geo-suite-gis").is_dir())
            self.assertTrue((out_dir / "geo-suite-track").is_dir())
            self.assertFalse((out_dir / "geo-suite-ai").exists())

            db_dir = out_dir / "geo-suite-core/src/main/resources/db"
            self.assertEqual(
                sorted(p.name for p in db_dir.iterdir() if p.is_dir()),
                ["migration", "migration-dm", "migration-mysql", "migration-og", "migration-oracle", "migration-sqlserver"],
            )
            track_db_dir = out_dir / "geo-suite-track/src/main/resources/db/track"
            self.assertEqual(
                sorted(p.name for p in track_db_dir.iterdir() if p.is_dir()),
                ["migration", "migration-mysql"],
            )


if __name__ == "__main__":
    unittest.main()
