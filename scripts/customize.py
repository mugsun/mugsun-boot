#!/usr/bin/env python3
"""Mugsun Boot 一键自定义包名、Maven 坐标、可选模块裁剪与数据库方言脚手架工具。

仅依赖 Python 3 标准库（零外部依赖）。示例：

    python3 scripts/customize.py \\
      --group-id com.acme.erp \\
      --artifact-id acme-erp \\
      --name "Acme ERP" \\
      --package com.acme.erp \\
      --modules ai \\
      --db postgresql \\
      --output /tmp/acme-erp

支持 --dry-run 预览改动，支持 --interactive 交互式引导。
"""

from __future__ import annotations

import argparse
import os
import re
import shutil
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Iterable
from xml.sax.saxutils import escape as xml_escape

SOURCE_GROUP_ID = "com.mugsun"
SOURCE_ARTIFACT_ID = "mugsun-boot"
SOURCE_PACKAGE = "com.mugsun.boot"
SOURCE_PACKAGE_PATH = "com/mugsun/boot"

MANDATORY_MODULES = ("core", "server")
OPTIONAL_MODULES = ("gis", "track", "ai")
MODULE_ALIASES = {"core", "server", "app"}

ALL_DIALECTS = ("postgresql", "mysql", "dameng", "opengauss", "oracle", "sqlserver")

DIALECT_META: dict[str, dict[str, str | None]] = {
    "postgresql": {
        "migration_dir": "migration",
        "track_migration_dir": "migration",
        "maven_profile": None,
        "jdbc_url": "jdbc:postgresql://${MUGSUN_DB_HOST:localhost}:${MUGSUN_DB_PORT:5432}/${MUGSUN_DB_NAME:mugsun}",
        "column_guard_label": "PG",
        "column_guard_type": "VARCHAR",
    },
    "mysql": {
        "migration_dir": "migration-mysql",
        "track_migration_dir": "migration-mysql",
        "maven_profile": "mysql",
        "jdbc_url": (
            "jdbc:mysql://${MUGSUN_DB_HOST:localhost}:${MUGSUN_DB_PORT:3306}/${MUGSUN_DB_NAME:mugsun}"
            "?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai"
            "&useSSL=false&allowPublicKeyRetrieval=true"
        ),
        "column_guard_label": "MySQL",
        "column_guard_type": "VARCHAR",
    },
    "dameng": {
        "migration_dir": "migration-dm",
        "track_migration_dir": "migration",
        "maven_profile": "dameng",
        "jdbc_url": "jdbc:dm://${MUGSUN_DB_HOST:localhost}:${MUGSUN_DB_PORT:5236}/${MUGSUN_DB_NAME:mugsun}",
        "column_guard_label": "DM8",
        "column_guard_type": "VARCHAR",
    },
    "opengauss": {
        "migration_dir": "migration-og",
        "track_migration_dir": "migration",
        "maven_profile": None,
        "jdbc_url": "jdbc:postgresql://${MUGSUN_DB_HOST:localhost}:${MUGSUN_DB_PORT:5432}/${MUGSUN_DB_NAME:mugsun}",
        "column_guard_label": "openGauss",
        "column_guard_type": "VARCHAR",
    },
    "oracle": {
        "migration_dir": "migration-oracle",
        "track_migration_dir": "migration",
        "maven_profile": "oracle",
        "jdbc_url": "jdbc:oracle:thin:@//${MUGSUN_DB_HOST:localhost}:${MUGSUN_DB_PORT:1521}/${MUGSUN_DB_NAME:FREEPDB1}",
        "column_guard_label": "Oracle",
        "column_guard_type": "VARCHAR2",
    },
    "sqlserver": {
        "migration_dir": "migration-sqlserver",
        "track_migration_dir": "migration",
        "maven_profile": "sqlserver",
        "jdbc_url": (
            "jdbc:sqlserver://${MUGSUN_DB_HOST:localhost}:${MUGSUN_DB_PORT:1433};"
            "databaseName=${MUGSUN_DB_NAME:mugsun};encrypt=false;trustServerCertificate=true"
        ),
        "column_guard_label": "SQLServer",
        "column_guard_type": "NVARCHAR",
    },
}

JAVA_KEYWORDS = frozenset({
    "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class",
    "const", "continue", "default", "do", "double", "else", "enum", "extends", "final",
    "finally", "float", "for", "goto", "if", "implements", "import", "instanceof", "int",
    "interface", "long", "native", "new", "package", "private", "protected", "public",
    "return", "short", "static", "strictfp", "super", "switch", "synchronized", "this",
    "throw", "throws", "transient", "try", "void", "volatile", "while", "true", "false",
    "null", "var", "yield", "record", "sealed", "permits", "_",
})

GROUP_ID_RE = re.compile(r"^[a-z][a-z0-9_-]*(?:\.[a-z][a-z0-9_-]*)+$")
ARTIFACT_ID_RE = re.compile(r"^[a-z][a-z0-9]*(?:-[a-z0-9]+)*$")
PACKAGE_RE = re.compile(r"^[a-z_][a-z0-9_]*(?:\.[a-z_][a-z0-9_]*)+$")

SKIP_DIR_NAMES = frozenset({
    ".git", "target", "logs", "__pycache__", ".idea", ".vscode", ".mvn-local", "node_modules",
})
SKIP_REL_PATHS = frozenset({
    "config/application-local.yml",
})
SKIP_FILE_SUFFIXES = (".pyc", ".pyo", ".tmp", ".log")
SKIP_FILE_NAMES = frozenset({".DS_Store"})

TEXT_EXTENSIONS = frozenset({
    ".java", ".xml", ".yml", ".yaml", ".properties", ".json", ".tpl", ".txt",
    ".md", ".sh", ".py", ".sql", ".toml", ".alloy", ".imports", ".factories",
    ".cmd", ".gitignore", ".dockerignore", ".conf", ".cnf", ".ini", ".example",
})
TEXT_FILENAMES = frozenset({
    "Dockerfile", "boot.Dockerfile", "init.Dockerfile", "mvnw", "LICENSE", "NOTICE",
    "org.springframework.boot.autoconfigure.AutoConfiguration.imports",
    "spring.factories",
})

# 内部模块名集合（只重写这些内部坐标，绝不改动 com.mugsun:mugsun-bom / mugsun-starter-*）
INTERNAL_MODULE_ARTIFACTS = frozenset({
    "mugsun-boot-core",
    "mugsun-boot-gis",
    "mugsun-boot-track",
    "mugsun-boot-ai",
    "mugsun-boot-server",
})

DEPENDENCY_BLOCK_RE = re.compile(r"[ \t]*<dependency>.*?</dependency>[ \t]*\r?\n?", re.DOTALL)
PROFILE_BLOCK_RE = re.compile(r"[ \t]*<profile>.*?</profile>[ \t]*\r?\n?", re.DOTALL)
EXECUTION_BLOCK_RE = re.compile(r"[ \t]*<execution>.*?</execution>[ \t]*\r?\n?", re.DOTALL)
I18N_BUNDLE_SENTINEL = "__MUGSUN_I18N_BUNDLE__"


@dataclass(frozen=True)
class CustomizeConfig:
    source_dir: Path
    output_dir: Path | None
    group_id: str
    artifact_id: str
    name: str
    package: str
    kept_optional_modules: tuple[str, ...]
    db: str
    dry_run: bool = False
    force: bool = False

    @property
    def pruned_optional_modules(self) -> tuple[str, ...]:
        return tuple(m for m in OPTIONAL_MODULES if m not in self.kept_optional_modules)

    @property
    def kept_all_modules(self) -> tuple[str, ...]:
        return ("core", *self.kept_optional_modules, "server")

    @property
    def package_path(self) -> str:
        return self.package.replace(".", "/")

    @property
    def escaped_package_regex(self) -> str:
        return self.package.replace(".", r"\.")

    @property
    def escaped_package_java(self) -> str:
        return self.package.replace(".", r"\\.")

    @property
    def kept_dialects(self) -> tuple[str, ...]:
        return ALL_DIALECTS if self.db == "all" else (self.db,)

    @property
    def removed_dialects(self) -> tuple[str, ...]:
        return () if self.db == "all" else tuple(d for d in ALL_DIALECTS if d != self.db)

    @property
    def kept_main_migration_dirs(self) -> tuple[str, ...]:
        return tuple(str(DIALECT_META[d]["migration_dir"]) for d in self.kept_dialects)

    @property
    def kept_track_migration_dirs(self) -> tuple[str, ...]:
        if "track" not in self.kept_optional_modules:
            return ()
        if self.db == "all":
            return ("migration", "migration-mysql")
        return (str(DIALECT_META[self.db]["track_migration_dir"]),)


@dataclass
class CustomizePlan:
    config: CustomizeConfig
    file_ops: list[tuple[Path, Path, bool]]  # (src_abs, dst_rel, is_java_relocated)
    pruned_files: list[str]


def validate_group_id(raw: str) -> str:
    value = raw.strip()
    if not value or not GROUP_ID_RE.match(value):
        raise ValueError(
            f"非法的 groupId '{raw}'：须为至少两段小写点分坐标（如 com.acme.erp），仅允许字母/数字/下划线/短横线"
        )
    for seg in value.split("."):
        if "--" in seg or seg.endswith("-"):
            raise ValueError(f"非法的 groupId 段 '{seg}'：不得包含连续短横线或以短横线结尾")
    return value


def validate_artifact_id(raw: str) -> str:
    value = raw.strip()
    if not value or not ARTIFACT_ID_RE.match(value) or len(value) > 50:
        raise ValueError(
            f"非法的 artifactId '{raw}'：须以小写字母开头，仅允许小写字母/数字与单短横线，且长度 <= 50（如 acme-erp）"
        )
    return value


def normalize_package_from_group_id(group_id: str) -> str:
    segments: list[str] = []
    for raw_seg in group_id.strip().lower().split("."):
        seg = re.sub(r"[^a-z0-9_]", "_", raw_seg)
        seg = re.sub(r"_+", "_", seg).strip("_")
        if not seg:
            seg = "pkg"
        if seg[0].isdigit() or seg in JAVA_KEYWORDS:
            seg = f"_{seg}"
        if seg == "_":
            seg = "_pkg"
        segments.append(seg)
    return validate_package(".".join(segments))


def validate_package(raw: str) -> str:
    value = raw.strip()
    if not value or not PACKAGE_RE.match(value):
        raise ValueError(
            f"非法的 Java 包名 '{raw}'：须为至少两段小写点分标识符（如 com.acme.erp）"
        )
    for seg in value.split("."):
        if seg in JAVA_KEYWORDS:
            raise ValueError(f"非法的 Java 包名 '{raw}'：'{seg}' 是 Java 保留关键字")
    if value == "com.mugsun.core" or value.startswith("com.mugsun.core."):
        raise ValueError(f"非法的 Java 包名 '{raw}'：不得与上游依赖 com.mugsun.core 命名空间冲突")
    return value


def validate_name(raw: str) -> str:
    value = raw.strip()
    if not value or len(value) > 80 or any(c in value for c in ("\r", "\n", "\t")):
        raise ValueError(f"非法的项目名称 '{raw}'：不能为空、不能含控制字符且长度 <= 80")
    return value


def default_display_name(artifact_id: str) -> str:
    return " ".join(part.capitalize() for part in artifact_id.split("-") if part)


def parse_modules(raw: str) -> tuple[str, ...]:
    cleaned = raw.strip().lower()
    if cleaned == "all":
        return OPTIONAL_MODULES
    if cleaned in ("", "none"):
        return ()
    tokens = [t.strip() for t in cleaned.split(",") if t.strip()]
    if not tokens:
        return ()
    if "none" in tokens and len(tokens) > 1:
        raise ValueError("--modules 中 'none' 不能与其他模块同时指定")
    if "all" in tokens and len(tokens) > 1:
        raise ValueError("--modules 中 'all' 不能与其他模块同时指定")
    selected: set[str] = set()
    for token in tokens:
        if token in OPTIONAL_MODULES:
            selected.add(token)
        elif token in MODULE_ALIASES:
            continue
        else:
            allowed = ", ".join((*OPTIONAL_MODULES, "all", "none"))
            raise ValueError(f"未知模块 '{token}'，可选值：{allowed}（core/server 为必选模块始终保留）")
    return tuple(m for m in OPTIONAL_MODULES if m in selected)


def validate_db(raw: str) -> str:
    value = raw.strip().lower()
    if value == "all" or value in ALL_DIALECTS:
        return value
    allowed = ", ".join(("all", *ALL_DIALECTS))
    raise ValueError(f"不支持的数据库方言 '{raw}'，可选值：{allowed}")


def validate_source_dir(source_dir: Path) -> Path:
    resolved = source_dir.resolve()
    if not (resolved / "pom.xml").is_file() or not (resolved / "mugsun-boot-core").is_dir():
        raise ValueError(f"源目录 '{resolved}' 不是有效的 mugsun-boot 仓库根目录")
    return resolved


def validate_output_dir(source_dir: Path, output_dir: Path | None, force: bool, dry_run: bool) -> Path | None:
    if output_dir is None:
        if dry_run:
            return None
        raise ValueError("必须提供 --output <目录>（仅预览时可使用 --dry-run）")
    resolved_src = source_dir.resolve()
    resolved_out = output_dir.resolve()
    if resolved_out == resolved_src or resolved_src in resolved_out.parents or resolved_out in resolved_src.parents:
        raise ValueError(f"输出目录 '{resolved_out}' 不能与源目录 '{resolved_src}' 相同或互为父子目录")
    if not dry_run and resolved_out.exists():
        if not resolved_out.is_dir():
            raise ValueError(f"输出路径 '{resolved_out}' 已存在且不是目录")
        if any(resolved_out.iterdir()) and not force:
            raise ValueError(f"输出目录 '{resolved_out}' 非空；为防误覆盖已中止（确认覆盖请追加 --force）")
    return resolved_out


def _is_pruned_path(rel_posix: str, cfg: CustomizeConfig) -> bool:
    pruned_mods = set(cfg.pruned_optional_modules)

    # 1) 整个被裁剪的可选模块目录
    for mod in pruned_mods:
        prefix = f"mugsun-boot-{mod}/"
        if rel_posix == f"mugsun-boot-{mod}" or rel_posix.startswith(prefix):
            return True

    # 2) 单数据库方言时裁剪无关迁移目录与多方言对照单测
    if cfg.db != "all":
        kept_main = set(cfg.kept_main_migration_dirs)
        m_main = re.match(r"^mugsun-boot-core/src/main/resources/db/(migration(?:-[a-z]+)?)/", rel_posix)
        if m_main and m_main.group(1) not in kept_main:
            return True

        kept_track = set(cfg.kept_track_migration_dirs)
        m_track = re.match(r"^mugsun-boot-track/src/main/resources/db/track/(migration(?:-[a-z]+)?)/", rel_posix)
        if m_track and m_track.group(1) not in kept_track:
            return True

        if rel_posix in {
            "mugsun-boot-core/src/test/java/com/mugsun/boot/db/FormTenantMigrationTest.java",
            "mugsun-boot-core/src/test/java/com/mugsun/boot/db/TenantCodeFullUniqueMigrationTest.java",
            "mugsun-boot-core/src/test/java/com/mugsun/boot/db/UniqueIndexDeleteFlagMigrationTest.java",
        }:
            return True
        if cfg.db != "opengauss" and rel_posix == (
            "mugsun-boot-core/src/test/java/com/mugsun/boot/db/OpenGaussMigrationBanTest.java"
        ):
            return True
        if cfg.db != "mysql" and rel_posix == (
            "mugsun-boot-track/src/test/java/com/mugsun/boot/track/TrackMysqlSchemaAdapterTest.java"
        ):
            return True

    # 3) 裁剪 mugsun-boot-server 中仅依赖被删可选模块的集成/单测
    if "ai" in pruned_mods:
        if rel_posix.startswith("mugsun-boot-server/src/test/java/com/mugsun/boot/ai/"):
            return True
        if rel_posix in {
            "mugsun-boot-server/src/test/java/com/mugsun/boot/ModuleRouteGuardTest.java",
            "mugsun-boot-server/src/test/java/com/mugsun/boot/ModuleGateApiTest.java",
            "mugsun-boot-server/src/test/java/com/mugsun/boot/DemoAccountsApiTest.java",
        }:
            return True

    if "gis" in pruned_mods:
        if rel_posix.startswith("mugsun-boot-server/src/test/java/com/mugsun/boot/gis/"):
            return True
        if rel_posix == "mugsun-boot-server/src/test/java/com/mugsun/boot/GisApiTest.java":
            return True

    if "track" in pruned_mods:
        if rel_posix.startswith("mugsun-boot-server/src/test/java/com/mugsun/boot/track/"):
            return True
        if rel_posix.startswith("mugsun-boot-server/src/test/resources/track/"):
            return True
        if rel_posix == "mugsun-boot-server/src/test/java/com/mugsun/boot/DemoAccountsApiTest.java":
            return True

    return False


def _map_destination_rel(rel_posix: str, cfg: CustomizeConfig) -> tuple[Path, bool]:
    """将源相对路径映射为输出相对路径，返回 (dst_rel, is_java_relocated)。"""
    dst = rel_posix
    java_relocated = False

    # 模块根目录重命名：mugsun-boot-<submod>/... -> <artifact_id>-<submod>/...
    for sub in ("core", "gis", "track", "ai", "server"):
        src_prefix = f"{SOURCE_ARTIFACT_ID}-{sub}/"
        if dst.startswith(src_prefix):
            dst = f"{cfg.artifact_id}-{sub}/" + dst[len(src_prefix):]
            break

    # Helm chart 目录重命名
    helm_prefix = f"deploy/k8s/helm/{SOURCE_ARTIFACT_ID}/"
    if dst.startswith(helm_prefix):
        dst = f"deploy/k8s/helm/{cfg.artifact_id}/" + dst[len(helm_prefix):]

    # Observability 告警规则文件重命名
    if dst == f"deploy/observability/{SOURCE_ARTIFACT_ID}-alerts.yml":
        dst = f"deploy/observability/{cfg.artifact_id}-alerts.yml"

    # Java 源码/测试包目录迁移：src/(main|test)/java/com/mugsun/boot/ -> src/(main|test)/java/<pkg_path>/
    java_marker_main = f"/src/main/java/{SOURCE_PACKAGE_PATH}/"
    java_marker_test = f"/src/test/java/{SOURCE_PACKAGE_PATH}/"
    if java_marker_main in dst:
        dst = dst.replace(java_marker_main, f"/src/main/java/{cfg.package_path}/", 1)
        java_relocated = True
    elif java_marker_test in dst:
        dst = dst.replace(java_marker_test, f"/src/test/java/{cfg.package_path}/", 1)
        java_relocated = True

    return Path(dst), java_relocated


def build_plan(cfg: CustomizeConfig) -> CustomizePlan:
    file_ops: list[tuple[Path, Path, bool]] = []
    pruned_files: list[str] = []
    src_root = cfg.source_dir

    for dirpath, dirnames, filenames in os.walk(src_root, topdown=True):
        dirnames[:] = sorted(d for d in dirnames if d not in SKIP_DIR_NAMES)
        cur_dir = Path(dirpath)
        rel_dir = cur_dir.relative_to(src_root)

        # 顶层被裁剪的可选模块目录：整树跳过并记录
        if rel_dir == Path("."):
            kept_dirnames = []
            for d in dirnames:
                if any(d == f"{SOURCE_ARTIFACT_ID}-{m}" for m in cfg.pruned_optional_modules):
                    pruned_files.append(f"{d}/")
                else:
                    kept_dirnames.append(d)
            dirnames[:] = kept_dirnames

        for filename in sorted(filenames):
            if filename in SKIP_FILE_NAMES or filename.endswith(SKIP_FILE_SUFFIXES):
                continue
            abs_file = cur_dir / filename
            rel_posix = abs_file.relative_to(src_root).as_posix()
            if rel_posix in SKIP_REL_PATHS:
                continue
            if _is_pruned_path(rel_posix, cfg):
                pruned_files.append(rel_posix)
                continue
            dst_rel, java_relocated = _map_destination_rel(rel_posix, cfg)
            file_ops.append((abs_file, dst_rel, java_relocated))

    return CustomizePlan(config=cfg, file_ops=file_ops, pruned_files=pruned_files)


def _is_text_file(path: Path) -> bool:
    if path.name in TEXT_FILENAMES:
        return True
    if path.suffix.lower() in TEXT_EXTENSIONS:
        return True
    # 检查是否为小体积纯 UTF-8 无 NUL 文本
    try:
        sample = path.read_bytes()[:4096]
    except OSError:
        return False
    if b"\x00" in sample:
        return False
    try:
        sample.decode("utf-8")
        return True
    except UnicodeDecodeError:
        return False


def _replace_dependency_block(match: re.Match[str], cfg: CustomizeConfig) -> str:
    block = match.group(0)
    art_m = re.search(r"<artifactId>\s*([^<\s]+)\s*</artifactId>", block)
    if not art_m:
        return block
    artifact = art_m.group(1)
    if artifact not in INTERNAL_MODULE_ARTIFACTS:
        # 严禁改动 com.mugsun:mugsun-bom 或 com.mugsun:mugsun-starter-* 等上游依赖
        return block
    for pruned in cfg.pruned_optional_modules:
        if artifact == f"{SOURCE_ARTIFACT_ID}-{pruned}":
            return ""
    suffix = artifact[len(SOURCE_ARTIFACT_ID):]  # "-core" / "-ai" ...
    updated = re.sub(
        r"(<groupId>\s*)" + re.escape(SOURCE_GROUP_ID) + r"(\s*</groupId>)",
        rf"\g<1>{cfg.group_id}\2",
        block,
        count=1,
    )
    updated = re.sub(
        r"(<artifactId>\s*)" + re.escape(artifact) + r"(\s*</artifactId>)",
        rf"\g<1>{cfg.artifact_id}{suffix}\2",
        updated,
        count=1,
    )
    return updated


def _rewrite_root_pom(text: str, cfg: CustomizeConfig) -> str:
    # 1) 根工程自身的 groupId / artifactId / name（紧跟在 </parent> 之后，绝不碰 spring-boot-starter-parent）
    parent_end = text.find("</parent>")
    if parent_end != -1:
        head = text[: parent_end + len("</parent>")]
        tail = text[parent_end + len("</parent>") :]
        tail = re.sub(
            r"(<groupId>)" + re.escape(SOURCE_GROUP_ID) + r"(</groupId>)",
            rf"\g<1>{cfg.group_id}\2",
            tail,
            count=1,
        )
        tail = re.sub(
            r"(<artifactId>)" + re.escape(SOURCE_ARTIFACT_ID) + r"(</artifactId>)",
            rf"\g<1>{cfg.artifact_id}\2",
            tail,
            count=1,
        )
        tail = re.sub(
            r"(<name>)" + re.escape(SOURCE_ARTIFACT_ID) + r"(</name>)",
            lambda m: f"{m.group(1)}{xml_escape(cfg.name)}{m.group(2)}",
            tail,
            count=1,
        )
        text = head + tail

    # 2) <modules> 区块：删掉裁剪模块、重命名保留模块
    def rewrite_modules(m: re.Match[str]) -> str:
        body = m.group(1)
        out_lines: list[str] = []
        for line in body.splitlines(keepends=True):
            mod_m = re.search(r"<module>\s*mugsun-boot-(core|gis|track|ai|server)\s*</module>", line)
            if mod_m:
                sub = mod_m.group(1)
                if sub in cfg.pruned_optional_modules:
                    continue
                line = line.replace(f"{SOURCE_ARTIFACT_ID}-{sub}", f"{cfg.artifact_id}-{sub}")
            out_lines.append(line)
        return "<modules>" + "".join(out_lines) + "</modules>"

    text = re.sub(r"<modules>(.*?)</modules>", rewrite_modules, text, count=1, flags=re.DOTALL)

    # 3) <dependencyManagement> 内的内部模块坐标（绝不修改 com.mugsun:mugsun-bom 与 enforcer 规则）
    text = DEPENDENCY_BLOCK_RE.sub(lambda m: _replace_dependency_block(m, cfg), text)

    # 4) PITest mutation profile 中的包名
    text = text.replace(f"{SOURCE_PACKAGE}.", f"{cfg.package}.")
    return text


def _rewrite_module_pom(text: str, sub: str, cfg: CustomizeConfig) -> str:
    # 1) <parent> 坐标改为新父工程坐标
    def rewrite_parent(m: re.Match[str]) -> str:
        block = m.group(0)
        block = re.sub(
            r"(<groupId>\s*)" + re.escape(SOURCE_GROUP_ID) + r"(\s*</groupId>)",
            rf"\g<1>{cfg.group_id}\2",
            block,
            count=1,
        )
        block = re.sub(
            r"(<artifactId>\s*)" + re.escape(SOURCE_ARTIFACT_ID) + r"(\s*</artifactId>)",
            rf"\g<1>{cfg.artifact_id}\2",
            block,
            count=1,
        )
        return block

    text = re.sub(r"<parent>.*?</parent>", rewrite_parent, text, count=1, flags=re.DOTALL)

    # 2) 模块自身 <artifactId> 与 <name>
    old_art = f"{SOURCE_ARTIFACT_ID}-{sub}"
    new_art = f"{cfg.artifact_id}-{sub}"
    text = re.sub(
        r"(<artifactId>\s*)" + re.escape(old_art) + r"(\s*</artifactId>)",
        rf"\g<1>{new_art}\2",
        text,
        count=1,
    )
    text = re.sub(
        r"(<name>\s*)" + re.escape(old_art) + r"(\s*</name>)",
        rf"\g<1>{new_art}\2",
        text,
        count=1,
    )

    # 3) <dependencies> 中的内部模块依赖（保留所有 com.mugsun:mugsun-starter-* 不变）
    text = DEPENDENCY_BLOCK_RE.sub(lambda m: _replace_dependency_block(m, cfg), text)

    if sub == "server":
        text = _rewrite_server_pom_extras(text, cfg)

    return text


def _rewrite_server_pom_extras(text: str, cfg: CustomizeConfig) -> str:
    # finalName 与 mainClass
    text = re.sub(
        r"(<finalName>\s*)" + re.escape(SOURCE_ARTIFACT_ID) + r"(\s*</finalName>)",
        rf"\g<1>{cfg.artifact_id}\2",
        text,
        count=1,
    )
    text = text.replace(f"{SOURCE_PACKAGE}.MugsunApplication", f"{cfg.package}.MugsunApplication")

    # 裁剪 surefire execution 与 exclude（ai-disabled-it / demo-accounts-it）
    pruned = set(cfg.pruned_optional_modules)
    if "ai" in pruned:
        text = re.sub(r"[ \t]*<exclude>\*\*/AiDisabledApiTest\.java</exclude>[ \t]*\r?\n", "", text)
        text = EXECUTION_BLOCK_RE.sub(
            lambda m: "" if re.search(r"<id>\s*ai-disabled-it\s*</id>", m.group(0)) else m.group(0),
            text,
        )
    if "ai" in pruned or "track" in pruned:
        text = re.sub(r"[ \t]*<exclude>\*\*/DemoAccountsApiTest\.java</exclude>[ \t]*\r?\n", "", text)
        text = EXECUTION_BLOCK_RE.sub(
            lambda m: "" if re.search(r"<id>\s*demo-accounts-it\s*</id>", m.group(0)) else m.group(0),
            text,
        )

    # 裁剪 single-module profiles，并清理全裁剪后的空 <dependencies> 块，按 --db 激活目标数据库 profile
    db_profile = None if cfg.db == "all" else DIALECT_META[cfg.db]["maven_profile"]

    def rewrite_profile(m: re.Match[str]) -> str:
        block = m.group(0)
        id_m = re.search(r"<id>\s*([^<\s]+)\s*</id>", block)
        if not id_m:
            return block
        pid = id_m.group(1)
        if pid in {"gis-only", "track-only", "ai-only"}:
            mod = pid.split("-", 1)[0]
            if mod in pruned:
                return ""
        if pid == "full":
            # 若可选模块全部裁剪，移除空的 <dependencies>...</dependencies>
            block = re.sub(r"[ \t]*<dependencies>\s*</dependencies>[ \t]*\r?\n?", "", block)
        if db_profile and pid == db_profile and "<activation>" not in block:
            block = re.sub(
                r"(<id>\s*" + re.escape(pid) + r"\s*</id>\r?\n)",
                r"\1\t\t\t<activation>\n\t\t\t\t<property>\n\t\t\t\t\t<name>!mugsun.db.custom</name>\n\t\t\t\t</property>\n\t\t\t</activation>\n",
                block,
                count=1,
            )
        return block

    text = PROFILE_BLOCK_RE.sub(rewrite_profile, text)
    return text


def _protect_i18n_names(text: str) -> str:
    return re.sub(
        r"mugsun-boot(-(ai|gis|track))?_en\.properties",
        lambda m: f"{I18N_BUNDLE_SENTINEL}{m.group(1) or ''}_en.properties",
        text,
    )


def _restore_i18n_names(text: str) -> str:
    return text.replace(I18N_BUNDLE_SENTINEL, SOURCE_ARTIFACT_ID)


def _rewrite_java_file(text: str, rel_posix: str, cfg: CustomizeConfig) -> str:
    # 先保护 i18n 资源文件名，避免把 mugsun-boot-ai_en.properties 改坏导致 *I18nBundleTest 失败
    text = _protect_i18n_names(text)

    # 1) 包名（普通、Java 双反斜杠正则、单反斜杠正则、文件路径）
    text = text.replace(SOURCE_PACKAGE, cfg.package)
    text = text.replace(r"com\\.mugsun\\.boot", cfg.escaped_package_java)
    text = text.replace(r"com\.mugsun\.boot", cfg.escaped_package_regex)
    text = text.replace(SOURCE_PACKAGE_PATH, cfg.package_path)

    # 2) 模块目录前缀（保留 i18n 家族前缀与 PingController 翻译原文不受影响）
    text = text.replace(f"{SOURCE_ARTIFACT_ID}-", f"{cfg.artifact_id}-")

    # 恢复受保护的 i18n 文件名
    text = _restore_i18n_names(text)

    # 3) 精确定向修补特定类（包根、模块裁剪、单方言守卫）
    if rel_posix == "mugsun-boot-core/src/main/java/com/mugsun/boot/MugsunApplication.java":
        text = _patch_application_class(text, cfg)
    elif rel_posix == "mugsun-boot-core/src/main/java/com/mugsun/boot/monitor/ErrorLogRecorder.java":
        text = text.replace('APP_PACKAGE = "com.mugsun"', f'APP_PACKAGE = "{cfg.package}"')
    elif rel_posix == "mugsun-boot-core/src/main/java/com/mugsun/boot/gen/GenRenderService.java":
        text = text.replace('"mugsun-boot/src/main/java/"', f'"{cfg.artifact_id}/src/main/java/"')
    elif rel_posix == "mugsun-boot-core/src/test/java/com/mugsun/boot/arch/TestComponentScanGuardTest.java":
        text = text.replace('findCandidateComponents("com.mugsun")', f'findCandidateComponents("{cfg.package}")')
    elif rel_posix == "mugsun-boot-server/src/test/java/com/mugsun/boot/demo/DemoReadOnlyEndpointsTest.java":
        text = text.replace('findCandidateComponents("com.mugsun")', f'findCandidateComponents("{cfg.package}")')
        if "track" in cfg.pruned_optional_modules:
            text = text.replace(
                "void allowlistOnlyNamesRealEndpoints() {\n",
                'void allowlistOnlyNamesRealEndpoints() {\n\t\tassumeTrue(fullAssembly(), "仅 full 装配校验");\n',
            )
    elif rel_posix == "mugsun-boot-server/src/test/java/com/mugsun/boot/demo/DemoRuntimeMappingTest.java":
        text = text.replace('.startsWith("com.mugsun.")', f'.startsWith("{cfg.package}.")')
    elif rel_posix == "mugsun-boot-server/src/test/java/com/mugsun/boot/config/TomcatSwallowSizeTest.java":
        if "track" in cfg.pruned_optional_modules:
            text = text.replace(
                f"import {cfg.package}.track.AbstractTrackIntegrationTest;",
                f"import {cfg.package}.AbstractIntegrationTest;",
            )
            text = text.replace("extends AbstractTrackIntegrationTest", "extends AbstractIntegrationTest")
    elif rel_posix == "mugsun-boot-server/src/test/java/com/mugsun/boot/SpringComponentConstructorAllModulesGuardTest.java":
        for mod in cfg.pruned_optional_modules:
            text = re.sub(
                r"[ \t]*assertThat\(scanned\)\.anyMatch\(c -> c\.startsWith\(\""
                + re.escape(cfg.package)
                + r"\."
                + re.escape(mod)
                + r"\.\"\)\);\r?\n",
                "",
                text,
            )
    elif rel_posix == "mugsun-boot-core/src/test/java/com/mugsun/boot/arch/RepoCleanlinessGuardTest.java":
        kept_literals = ", ".join(f'"{cfg.artifact_id}-{m}"' for m in cfg.kept_all_modules)
        text = re.sub(
            r"\.contains\([^)]*\);",
            f".contains({kept_literals});",
            text,
            count=1,
        )
    elif rel_posix == "mugsun-boot-core/src/test/java/com/mugsun/boot/arch/ModuleSwitchGuardTest.java":
        text = _patch_module_switch_guard(text, cfg)
    elif rel_posix == "mugsun-boot-core/src/test/java/com/mugsun/boot/arch/SpringComponentConstructorGuardTest.java":
        if cfg.pruned_optional_modules:
            text = text.replace(
                "\t\tfor (String module : MODULES) {\n\t\t\tassertThat(perModuleCounts.getOrDefault(module, 0))",
                "\t\tfor (String module : MODULES) {\n\t\t\tif (!Files.isDirectory(repoRoot().resolve(module))) {\n\t\t\t\tcontinue;\n\t\t\t}\n\t\t\tassertThat(perModuleCounts.getOrDefault(module, 0))",
            )
    elif rel_posix == "mugsun-boot-core/src/test/java/com/mugsun/boot/arch/SpiContractGuardTest.java":
        if "ai" in cfg.pruned_optional_modules:
            text = re.sub(
                r"[ \t]*String mcpFilter = Files\.readString\(.*?assertThat\(mcpFilter\)\.doesNotContain\([^\r\n]+\);\r?\n",
                "",
                text,
                flags=re.DOTALL,
            )
    elif rel_posix == "mugsun-boot-ai/src/test/java/com/mugsun/boot/ai/SpringAiSurfaceGuardTest.java":
        if cfg.pruned_optional_modules:
            expected_poms = 1 + len(cfg.kept_all_modules)
            text = text.replace(
                "assertThat(poms).hasSizeGreaterThan(4);",
                f"assertThat(poms).hasSizeGreaterThanOrEqualTo({expected_poms});",
            )
    elif rel_posix == "mugsun-boot-core/src/test/java/com/mugsun/boot/config/DatasourceEnvOverrideTest.java":
        text = _patch_datasource_env_override_test(text, cfg)
    elif rel_posix == "mugsun-boot-core/src/test/java/com/mugsun/boot/demo/DemoAccountsSqlGrantTest.java":
        if cfg.db != "all":
            mig_dir = str(DIALECT_META[cfg.db]["migration_dir"])
            text = text.replace(
                'MODULE.resolve("src/main/resources/db/migration")',
                f'MODULE.resolve("src/main/resources/db/{mig_dir}")',
            )
    elif rel_posix == "mugsun-boot-core/src/test/java/com/mugsun/boot/security/CredentialRandomnessGuardTest.java":
        if "ai" in cfg.pruned_optional_modules:
            text = _remove_ai_entries_from_value_source(text, cfg)
    elif rel_posix == "mugsun-boot-core/src/test/java/com/mugsun/boot/db/SingleBaselineMigrationGuardTest.java":
        text = _patch_single_baseline_guard(text, cfg)
    elif rel_posix == "mugsun-boot-core/src/test/java/com/mugsun/boot/db/SqlReservedWordGuardTest.java":
        text = _patch_sql_reserved_word_guard(text, cfg)
    elif rel_posix == "mugsun-boot-core/src/test/java/com/mugsun/boot/db/ColumnCapacityGuardTest.java":
        text = _patch_column_capacity_guard(text, cfg)
    elif rel_posix == "mugsun-boot-core/src/test/java/com/mugsun/boot/arch/ProtectedTableGuardTest.java":
        text = _patch_dialect_dir_list(text, "MIGRATION_DIRS", cfg)
        if cfg.db != "all":
            old_dir = f'"{cfg.artifact_id}-core/src/main/resources/db/migration"'
            text = text.replace(f"tmp.resolve({old_dir})", "tmp.resolve(MIGRATION_DIRS.get(0))")
            text = text.replace(f"perDirCounts.get({old_dir})", "perDirCounts.get(MIGRATION_DIRS.get(0))")
    elif rel_posix == "mugsun-boot-core/src/test/java/com/mugsun/boot/security/HighVolumeIndexGuardTest.java":
        text = _patch_dialect_dir_list(text, "DIALECT_DIRS", cfg)
    elif rel_posix == "mugsun-boot-track/src/test/java/com/mugsun/boot/track/TrackStorageGuardTest.java":
        if cfg.db != "all":
            kept_dir = str(DIALECT_META[cfg.db]["migration_dir"])
            if kept_dir in {"migration", "migration-dm", "migration-og"}:
                text = text.replace(
                    'List.of("migration", "migration-dm", "migration-og")',
                    f'List.of("{kept_dir}")',
                )
            else:
                text = text.replace(
                    'List.of("migration", "migration-dm", "migration-og")',
                    "List.of()",
                )

    return text


def _patch_application_class(text: str, cfg: CustomizeConfig) -> str:
    if not cfg.pruned_optional_modules:
        return text
    kept_opt = cfg.kept_optional_modules
    if not kept_opt:
        replacement = f'@ComponentScan(basePackages = "{cfg.package}")'
        text = re.sub(
            r"@ComponentScan\s*\(\s*basePackages\s*=\s*\"[^\"]+\"\s*,\s*excludeFilters\s*=\s*\{.*?\}\s*\)",
            replacement,
            text,
            count=1,
            flags=re.DOTALL,
        )
        text = text.replace("import org.springframework.context.annotation.FilterType;\n", "")
        return text

    filter_lines = ",\n".join(
        f'\t\t@ComponentScan.Filter(type = FilterType.REGEX, pattern = "{cfg.escaped_package_java}\\\\.{m}\\\\..*")'
        for m in kept_opt
    )
    replacement = (
        f'@ComponentScan(\n'
        f'\tbasePackages = "{cfg.package}",\n'
        f'\texcludeFilters = {{\n'
        f'{filter_lines}\n'
        f'\t}}\n'
        f')'
    )
    return re.sub(
        r"@ComponentScan\s*\(\s*basePackages\s*=\s*\"[^\"]+\"\s*,\s*excludeFilters\s*=\s*\{.*?\}\s*\)",
        lambda _m: replacement,
        text,
        count=1,
        flags=re.DOTALL,
    )


def _patch_module_switch_guard(text: str, cfg: CustomizeConfig) -> str:
    if not cfg.pruned_optional_modules:
        return text
    entries = []
    cap_map = {"ai": "Ai", "gis": "Gis", "track": "Track"}
    for mod in ("ai", "gis", "track"):
        if mod in cfg.kept_optional_modules:
            cls = f"{cap_map[mod]}AutoConfiguration.java"
            entries.append(
                f'\t\t"{cfg.artifact_id}-{mod}/src/main/java/{cfg.package_path}/{mod}/{cls}", "mugsun.{mod}.enabled"'
            )
    if entries:
        map_expr = "Map.of(\n" + ",\n".join(entries) + ");"
    else:
        map_expr = "Map.of();"
    return re.sub(
        r"static final Map<String, String> EXPECTED = Map\.of\(.*?\);",
        f"static final Map<String, String> EXPECTED = {map_expr}",
        text,
        count=1,
        flags=re.DOTALL,
    )


def _remove_ai_entries_from_value_source(text: str, cfg: CustomizeConfig) -> str:
    def rewrite_vs(m: re.Match[str]) -> str:
        items = re.findall(r'"([^"]+)"', m.group(1))
        kept = [item for item in items if not item.startswith(f"{cfg.artifact_id}-ai/")]
        joined = ",\n\t\t".join(f'"{item}"' for item in kept)
        return f"@ValueSource(strings = {{\n\t\t{joined}}})"

    return re.sub(r"@ValueSource\(strings = \{(.*?)\}\)", rewrite_vs, text, count=1, flags=re.DOTALL)


def _format_string_list(items: Iterable[str]) -> str:
    seq = list(items)
    if not seq:
        return "List.of()"
    body = ",\n".join(f'\t\t"{item}"' for item in seq)
    return f"List.of(\n{body}\n\t)"


def _patch_dialect_dir_list(text: str, const_name: str, cfg: CustomizeConfig) -> str:
    if cfg.db == "all":
        return text
    dirs = [f"{cfg.artifact_id}-core/src/main/resources/db/{d}" for d in cfg.kept_main_migration_dirs]
    return re.sub(
        rf"private static final List<String> {const_name} = List\.of\(.*?\);",
        f"private static final List<String> {const_name} = {_format_string_list(dirs)};",
        text,
        count=1,
        flags=re.DOTALL,
    )


def _patch_single_baseline_guard(text: str, cfg: CustomizeConfig) -> str:
    if cfg.db != "all":
        text = _patch_dialect_dir_list(text, "MAIN_DIRS", cfg)
    if "track" in cfg.pruned_optional_modules or cfg.db != "all":
        track_dirs = [
            f"{cfg.artifact_id}-track/src/main/resources/db/track/{d}"
            for d in cfg.kept_track_migration_dirs
        ]
        text = re.sub(
            r"private static final List<String> TRACK_DIRS = List\.of\(.*?\);",
            f"private static final List<String> TRACK_DIRS = {_format_string_list(track_dirs)};",
            text,
            count=1,
            flags=re.DOTALL,
        )
    if "track" in cfg.pruned_optional_modules:
        text = text.replace(
            f'Files.isDirectory(dir.resolve("{cfg.artifact_id}-core"))\n\t\t\t\t&& Files.isDirectory(dir.resolve("{cfg.artifact_id}-track"))',
            f'Files.isDirectory(dir.resolve("{cfg.artifact_id}-core"))\n\t\t\t\t&& Files.isRegularFile(dir.resolve("pom.xml"))',
        )
    if cfg.db != "all" or "track" in cfg.pruned_optional_modules:
        # 让反证夹具自适应剩余的 MAIN_DIRS / TRACK_DIRS 数量
        adaptive_fixture = """\t@Test
\t@DisplayName("反证夹具：多出增量脚本或旧版基线名均被守卫拦截")
\tvoid guardRejectsExtraIncrementalWrongNameOrNestedSql(@TempDir Path tmp) throws IOException {
\t\tfor (String rel : MAIN_DIRS) {
\t\t\tPath dir = tmp.resolve(rel);
\t\t\tFiles.createDirectories(dir);
\t\t\tFiles.writeString(dir.resolve(MigrationBaseline.MAIN), "SELECT 1;\\n", StandardCharsets.UTF_8);
\t\t}
\t\tfor (String rel : TRACK_DIRS) {
\t\t\tPath dir = tmp.resolve(rel);
\t\t\tFiles.createDirectories(dir);
\t\t\tFiles.writeString(dir.resolve(MigrationBaseline.TRACK), "SELECT 1;\\n", StandardCharsets.UTF_8);
\t\t}

\t\tFiles.writeString(tmp.resolve(MAIN_DIRS.get(0)).resolve("V2__extra.sql"), "SELECT 1;\\n", StandardCharsets.UTF_8);
\t\tList<String> violations = verifyAll(tmp);
\t\tassertThat(violations).hasSize(1);
\t\tassertThat(violations.get(0)).contains("V2__extra.sql");
\t}"""
        text = re.sub(
            r"\t@Test\s*@DisplayName\(\"反证夹具：[^\"]*\"\)\s*void guardRejectsExtraIncrementalWrongNameOrNestedSql\(@TempDir Path tmp\) throws IOException \{.*?\n\t\}",
            lambda _m: adaptive_fixture,
            text,
            count=1,
            flags=re.DOTALL,
        )
    return text


def _patch_sql_reserved_word_guard(text: str, cfg: CustomizeConfig) -> str:
    if cfg.db != "all":
        text = _patch_dialect_dir_list(text, "MAIN_DIRS", cfg)
    if "track" in cfg.pruned_optional_modules or cfg.db != "all":
        track_dirs = [
            f"{cfg.artifact_id}-track/src/main/resources/db/track/{d}"
            for d in cfg.kept_track_migration_dirs
        ]
        text = re.sub(
            r"private static final List<String> TRACK_DIRS = List\.of\(.*?\);",
            f"private static final List<String> TRACK_DIRS = {_format_string_list(track_dirs)};",
            text,
            count=1,
            flags=re.DOTALL,
        )
    if "track" in cfg.pruned_optional_modules:
        text = text.replace(
            f'Files.isDirectory(dir.resolve("{cfg.artifact_id}-core"))\n\t\t\t\t&& Files.isDirectory(dir.resolve("{cfg.artifact_id}-track"))',
            f'Files.isDirectory(dir.resolve("{cfg.artifact_id}-core"))\n\t\t\t\t&& Files.isRegularFile(dir.resolve("pom.xml"))',
        )
    return text


def _patch_datasource_env_override_test(text: str, cfg: CustomizeConfig) -> str:
    if cfg.db == "all":
        return text
    tpl = str(DIALECT_META[cfg.db]["jdbc_url"])
    default_url = re.sub(r"\$\{[^:}]+:([^}]*)\}", r"\1", tpl)
    overridden_url = (
        re.sub(r"\$\{MUGSUN_DB_HOST:[^}]*\}", "db.local", tpl)
    )
    overridden_url = re.sub(r"\$\{MUGSUN_DB_PORT:[^}]*\}", "55432", overridden_url)
    overridden_url = re.sub(r"\$\{MUGSUN_DB_NAME:[^}]*\}", "dev", overridden_url)
    text = text.replace('"jdbc:postgresql://localhost:5432/mugsun"', f'"{default_url}"')
    text = text.replace('"jdbc:postgresql://db.local:55432/dev"', f'"{overridden_url}"')
    return text


def _patch_column_capacity_guard(text: str, cfg: CustomizeConfig) -> str:
    if cfg.db == "all":
        return text
    meta = DIALECT_META[cfg.db]
    entry = f'new String[]{{"{meta["migration_dir"]}", "{meta["column_guard_label"]}", "{meta["column_guard_type"]}"}}'
    text = re.sub(
        r"private static final List<String\[\]> DIALECTS = List\.of\(.*?\);",
        lambda _m: f"private static final List<String[]> DIALECTS = List.<String[]>of(\n\t\t{entry}\n\t);",
        text,
        count=1,
        flags=re.DOTALL,
    )
    if cfg.db != "oracle":
        text = re.sub(
            r"\n\t@Test\s*@DisplayName\(\"Oracle V1__baseline\.sql[^\"]*\"\)\s*void oracleBaselineForbidsEmptyStringDefaultNotNullAndDuplicateModifyNotNull\(\) throws IOException \{.*?\n\t\}\n",
            "\n",
            text,
            count=1,
            flags=re.DOTALL,
        )
    return text


def _rewrite_application_yml(text: str, cfg: CustomizeConfig) -> str:
    # 1) spring.application.name
    text = re.sub(
        r"(^\s*name:\s*)" + re.escape(SOURCE_ARTIFACT_ID) + r"(\s*$)",
        rf"\g<1>{cfg.artifact_id}\2",
        text,
        count=1,
        flags=re.MULTILINE,
    )

    # 2) 移除已裁剪可选模块的 optional:classpath import
    for mod in cfg.pruned_optional_modules:
        text = re.sub(
            rf"^[ \t]*-\s*optional:classpath:mugsun-module-{re.escape(mod)}\.yml[ \t]*\r?\n",
            "",
            text,
            flags=re.MULTILINE,
        )

    # 3) TOTP issuer 展示名
    text = text.replace(
        "issuer: ${MUGSUN_TOTP_ISSUER:Mugsun}",
        f"issuer: ${{MUGSUN_TOTP_ISSUER:{cfg.name}}}",
    )

    # 4) 单方言数据库默认配置（Flyway locations + 默认主库 JDBC URL）
    if cfg.db != "all":
        meta = DIALECT_META[cfg.db]
        mig_dir = str(meta["migration_dir"])
        jdbc_url = str(meta["jdbc_url"])
        text = re.sub(
            r"(^\s*locations:\s*)classpath:db/migration(\s*$)",
            rf"\g<1>classpath:db/{mig_dir}\2",
            text,
            count=1,
            flags=re.MULTILINE,
        )
        text = re.sub(
            r"(^\s*url:\s*\$\{MUGSUN_DB_URL:)jdbc:postgresql://[^\r\n]+\}(\s*$)",
            lambda m: f"{m.group(1)}{jdbc_url}}}{m.group(2)}",
            text,
            count=1,
            flags=re.MULTILINE,
        )

    return text


def _rewrite_dockerfile(text: str, cfg: CustomizeConfig, parent_context: bool) -> str:
    # 1) 移除已裁剪模块的 COPY 行
    for mod in cfg.pruned_optional_modules:
        text = re.sub(
            rf"^[ \t]*COPY[ \t]+(?:{re.escape(SOURCE_ARTIFACT_ID)}/)?{re.escape(SOURCE_ARTIFACT_ID)}-{mod}/.*\r?\n",
            "",
            text,
            flags=re.MULTILINE,
        )

    # 2) 单数据库方言时收敛默认 MUGSUN_DB_PROFILES
    if cfg.db != "all":
        prof = DIALECT_META[cfg.db]["maven_profile"]
        profiles_val = f"full,{prof}" if prof else "full"
        text = re.sub(
            r'(ARG\s+MUGSUN_DB_PROFILES=")[^"]+(")',
            rf"\g<1>{profiles_val}\2",
            text,
        )

    # 3) 重命名模块目录、jar 产物、构建参数和 OCI 标签
    if parent_context:
        text = text.replace(f"COPY {SOURCE_ARTIFACT_ID}/", f"COPY {cfg.artifact_id}/")
    text = text.replace(f"{SOURCE_ARTIFACT_ID}-", f"{cfg.artifact_id}-")
    text = text.replace(f"target/{SOURCE_ARTIFACT_ID}.jar", f"target/{cfg.artifact_id}.jar")
    text = text.replace(
        f'org.opencontainers.image.title="{SOURCE_ARTIFACT_ID}"',
        f'org.opencontainers.image.title="{cfg.artifact_id}"',
    )
    text = text.replace(
        'org.opencontainers.image.description="Mugsun 快速开发平台后端"',
        f'org.opencontainers.image.description="{cfg.name}"',
    )
    return text


def _rewrite_helm_file(text: str, rel_posix: str, cfg: CustomizeConfig) -> str:
    if rel_posix.endswith("/Chart.yaml"):
        text = re.sub(
            r"(^name:\s*)" + re.escape(SOURCE_ARTIFACT_ID) + r"(\s*$)",
            rf"\g<1>{cfg.artifact_id}\2",
            text,
            count=1,
            flags=re.MULTILINE,
        )
        text = re.sub(
            r"^description:.*$",
            f"description: Production-hardened Helm chart for {cfg.name}",
            text,
            count=1,
            flags=re.MULTILINE,
        )
        text = text.replace(f"  - {SOURCE_ARTIFACT_ID}\n", f"  - {cfg.artifact_id}\n")
        return text

    if rel_posix.endswith("/values.yaml"):
        text = text.replace(f"/{SOURCE_ARTIFACT_ID}", f"/{cfg.artifact_id}")
        text = text.replace(f'"{SOURCE_ARTIFACT_ID}"', f'"{cfg.artifact_id}"')
        text = text.replace(f'"{SOURCE_ARTIFACT_ID}-secrets"', f'"{cfg.artifact_id}-secrets"')
        for mod in cfg.pruned_optional_modules:
            text = re.sub(
                rf"(^\s*{mod}:\s*\r?\n\s*enabled:\s*)true(\s*$)",
                r"\g<1>false\2",
                text,
                count=1,
                flags=re.MULTILINE,
            )
        return text

    # Helm templates/*.yaml 与 _helpers.tpl
    return text.replace(SOURCE_ARTIFACT_ID, cfg.artifact_id)


def _rewrite_generic_config(text: str, rel_posix: str, cfg: CustomizeConfig) -> str:
    # Spring AutoConfiguration.imports / spring.factories / logback / flow json / templates / golden / spotbugs / gitleaks
    if rel_posix == "config/spotbugs-exclude.xml":
        text = text.replace(r"com\.mugsun\.boot", cfg.escaped_package_regex)
        text = text.replace(SOURCE_PACKAGE, cfg.package)
        return text

    if rel_posix == "mugsun-boot-core/src/main/resources/logback-spring.xml":
        text = text.replace(SOURCE_PACKAGE, cfg.package)
        text = text.replace(f'defaultValue="{SOURCE_ARTIFACT_ID}"', f'defaultValue="{cfg.artifact_id}"')
        return text

    if rel_posix == ".gitleaks.toml":
        text = text.replace(f"{SOURCE_ARTIFACT_ID}-", f"{cfg.artifact_id}-")
        text = text.replace(SOURCE_PACKAGE_PATH, cfg.package_path)
        return text

    if rel_posix.startswith("deploy/observability/"):
        text = text.replace(SOURCE_ARTIFACT_ID, cfg.artifact_id)
        return text

    if rel_posix.startswith("mugsun-boot-core/src/main/resources/generator/templates/") or rel_posix.startswith(
        "mugsun-boot-core/src/test/resources/generator/golden/"
    ):
        return text.replace(SOURCE_PACKAGE, cfg.package)

    if rel_posix.startswith("mugsun-boot-core/src/main/resources/flow/"):
        return text.replace(SOURCE_PACKAGE, cfg.package)

    if "/META-INF/spring/" in rel_posix or rel_posix.endswith("/META-INF/spring.factories"):
        return text.replace(SOURCE_PACKAGE, cfg.package)

    if rel_posix.endswith(".yml") or rel_posix.endswith(".yaml"):
        text = text.replace(SOURCE_PACKAGE, cfg.package)
        text = text.replace(f"{SOURCE_ARTIFACT_ID}-", f"{cfg.artifact_id}-")
        return text

    return text


def rewrite_content(rel_posix: str, text: str, cfg: CustomizeConfig) -> str:
    if rel_posix == "pom.xml":
        return _rewrite_root_pom(text, cfg)

    m_mod_pom = re.match(r"^mugsun-boot-(core|gis|track|ai|server)/pom\.xml$", rel_posix)
    if m_mod_pom:
        return _rewrite_module_pom(text, m_mod_pom.group(1), cfg)

    if rel_posix.endswith(".java"):
        return _rewrite_java_file(text, rel_posix, cfg)

    if rel_posix == "mugsun-boot-core/src/main/resources/application.yml":
        return _rewrite_application_yml(text, cfg)

    if rel_posix == "Dockerfile":
        return _rewrite_dockerfile(text, cfg, parent_context=True)

    if rel_posix == "docker/full/boot.Dockerfile":
        return _rewrite_dockerfile(text, cfg, parent_context=False)

    if rel_posix.startswith(f"deploy/k8s/helm/{SOURCE_ARTIFACT_ID}/"):
        return _rewrite_helm_file(text, rel_posix, cfg)

    return _rewrite_generic_config(text, rel_posix, cfg)


def execute_plan(plan: CustomizePlan) -> dict[str, int]:
    cfg = plan.config
    rewritten_count = 0
    java_relocated_count = sum(1 for _, _, reloc in plan.file_ops if reloc)

    if cfg.dry_run:
        for src_abs, _, _ in plan.file_ops:
            rel_posix = src_abs.relative_to(cfg.source_dir).as_posix()
            if _is_text_file(src_abs):
                orig = src_abs.read_text(encoding="utf-8", errors="surrogateescape")
                if rewrite_content(rel_posix, orig, cfg) != orig:
                    rewritten_count += 1
        return {
            "total_files": len(plan.file_ops),
            "java_relocated": java_relocated_count,
            "files_rewritten": rewritten_count,
            "pruned_entries": len(plan.pruned_files),
        }

    assert cfg.output_dir is not None
    out_root = cfg.output_dir
    if out_root.exists():
        if cfg.force:
            for child in out_root.iterdir():
                if child.is_dir() and not child.is_symlink():
                    shutil.rmtree(child)
                else:
                    child.unlink()
    else:
        out_root.mkdir(parents=True, exist_ok=True)

    for src_abs, dst_rel, _ in plan.file_ops:
        dst_abs = out_root / dst_rel
        dst_abs.parent.mkdir(parents=True, exist_ok=True)
        rel_posix = src_abs.relative_to(cfg.source_dir).as_posix()
        if src_abs.is_symlink():
            link_target = os.readlink(src_abs)
            if dst_abs.exists() or dst_abs.is_symlink():
                dst_abs.unlink()
            os.symlink(link_target, dst_abs)
            continue

        if _is_text_file(src_abs):
            orig = src_abs.read_text(encoding="utf-8", errors="surrogateescape")
            updated = rewrite_content(rel_posix, orig, cfg)
            if updated != orig:
                rewritten_count += 1
            dst_abs.write_text(updated, encoding="utf-8", errors="surrogateescape")
            shutil.copymode(src_abs, dst_abs)
        else:
            shutil.copy2(src_abs, dst_abs)

    return {
        "total_files": len(plan.file_ops),
        "java_relocated": java_relocated_count,
        "files_rewritten": rewritten_count,
        "pruned_entries": len(plan.pruned_files),
    }


def format_summary(plan: CustomizePlan, stats: dict[str, int]) -> str:
    cfg = plan.config
    mode = "DRY-RUN（未写入任何文件）" if cfg.dry_run else "DONE（已生成目标工程）"
    kept_mods = ", ".join(f"{cfg.artifact_id}-{m}" for m in cfg.kept_all_modules)
    pruned_mods = (
        ", ".join(f"{SOURCE_ARTIFACT_ID}-{m}" for m in cfg.pruned_optional_modules)
        if cfg.pruned_optional_modules
        else "无"
    )
    removed_dialects = ", ".join(cfg.removed_dialects) if cfg.removed_dialects else "无"
    lines = [
        f"=== Mugsun Boot Customizer [{mode}] ===",
        f"源仓库:       {cfg.source_dir}",
        f"输出目录:     {cfg.output_dir if cfg.output_dir else '(dry-run 未指定)'}",
        f"Maven 坐标:   {SOURCE_GROUP_ID}:{SOURCE_ARTIFACT_ID} -> {cfg.group_id}:{cfg.artifact_id}",
        f"项目名称:     {cfg.name}",
        f"Java 包根:    {SOURCE_PACKAGE} -> {cfg.package}",
        f"保留模块:     {kept_mods}",
        f"裁剪模块:     {pruned_mods}",
        f"数据库方言:   {cfg.db}（保留迁移目录: {', '.join(cfg.kept_main_migration_dirs)}；移除方言: {removed_dialects}）",
        f"文件统计:     计划输出 {stats['total_files']} 个文件 / 重写 {stats['files_rewritten']} 个文件 / "
        f"迁移 Java 路径 {stats['java_relocated']} 个 / 裁剪 {stats['pruned_entries']} 项",
    ]
    if not cfg.dry_run and cfg.output_dir:
        lines.append("")
        lines.append("下一步验证命令：")
        lines.append(f"  cd {cfg.output_dir}")
        lines.append("  ./mvnw -B -Pfast test")
    return "\n".join(lines)


def _prompt_with_default(label: str, default: str | None = None) -> str:
    suffix = f" [{default}]" if default is not None else ""
    while True:
        raw = input(f"{label}{suffix}: ").strip()
        if raw:
            return raw
        if default is not None:
            return default


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="customize.py",
        description=(
            "将 mugsun-boot 一键自定义为业务自有工程（重写 Maven 坐标、Java 包根、模块裁剪、"
            "数据库方言配置与 Dockerfile/Helm 清单，完整保留上游 com.mugsun:mugsun-bom 依赖）。"
        ),
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=(
            "示例：\n"
            "  python3 scripts/customize.py --group-id com.acme.erp --artifact-id acme-erp \\\n"
            "    --name \"Acme ERP\" --modules ai --db postgresql --output /tmp/acme-erp\n"
            "  python3 scripts/customize.py --group-id io.demo.ops --artifact-id ops-platform \\\n"
            "    --modules none --db mysql --dry-run\n"
            "  python3 scripts/customize.py --interactive"
        ),
    )
    parser.add_argument(
        "--source",
        type=Path,
        default=Path(__file__).resolve().parents[1],
        help="mugsun-boot 源仓库根目录（默认自动定位为本脚本所在仓库根）",
    )
    parser.add_argument(
        "-o",
        "--output",
        type=Path,
        default=None,
        help="目标输出目录（非 --dry-run 时必填；非空目录默认拒绝覆盖，除非加 --force）",
    )
    parser.add_argument(
        "-f",
        "--force",
        action="store_true",
        help="允许清空并覆盖已存在的非空输出目录",
    )
    parser.add_argument(
        "--group-id",
        dest="group_id",
        default=None,
        help="新 Maven groupId（如 com.acme.erp；必填）",
    )
    parser.add_argument(
        "--artifact-id",
        dest="artifact_id",
        default=None,
        help="新 Maven artifactId 与模块前缀（如 acme-erp；必填）",
    )
    parser.add_argument(
        "--name",
        default=None,
        help='项目展示名称（如 "Acme ERP"，默认按 artifact-id 自动生成）',
    )
    parser.add_argument(
        "--package",
        dest="package",
        default=None,
        help="新 Java 根包名（如 com.acme.erp；默认由 group-id 规范化生成）",
    )
    parser.add_argument(
        "--modules",
        default="all",
        help="保留的可选模块列表（逗号分隔）：all | none | gis,track,ai（core 与 server 始终保留，默认 all）",
    )
    parser.add_argument(
        "--db",
        default="all",
        help="数据库方言：all | postgresql | mysql | dameng | opengauss | oracle | sqlserver（默认 all）",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="仅输出重命名、裁剪模块与文件统计预览，不写入磁盘",
    )
    parser.add_argument(
        "--interactive",
        action="store_true",
        help="启动交互式引导问答（补齐未通过参数传入的选项）",
    )
    return parser


def resolve_config(args: argparse.Namespace) -> CustomizeConfig:
    group_id_raw = args.group_id
    artifact_id_raw = args.artifact_id
    name_raw = args.name
    package_raw = args.package
    modules_raw = args.modules
    db_raw = args.db
    output_raw = args.output

    if args.interactive:
        if not group_id_raw:
            group_id_raw = _prompt_with_default("Maven groupId（例如 com.acme.erp）")
        if not artifact_id_raw:
            artifact_id_raw = _prompt_with_default("Maven artifactId（例如 acme-erp）")
        if not name_raw:
            name_raw = _prompt_with_default("项目名称", default_display_name(artifact_id_raw.strip()))
        if not package_raw:
            suggested_pkg = normalize_package_from_group_id(validate_group_id(group_id_raw))
            package_raw = _prompt_with_default("Java 根包名", suggested_pkg)
        modules_raw = _prompt_with_default("保留的可选模块（all / none / gis,track,ai）", modules_raw)
        db_raw = _prompt_with_default(f"数据库方言（all / {'/'.join(ALL_DIALECTS)}）", db_raw)
        if output_raw is None and not args.dry_run:
            output_raw = Path(_prompt_with_default("输出目录"))

    if not group_id_raw:
        raise ValueError("缺少必填参数 --group-id（例如 --group-id com.acme.erp）")
    if not artifact_id_raw:
        raise ValueError("缺少必填参数 --artifact-id（例如 --artifact-id acme-erp）")

    source_dir = validate_source_dir(args.source)
    group_id = validate_group_id(group_id_raw)
    artifact_id = validate_artifact_id(artifact_id_raw)
    name = validate_name(name_raw if name_raw is not None else default_display_name(artifact_id))
    package = validate_package(package_raw) if package_raw else normalize_package_from_group_id(group_id)
    kept_optional = parse_modules(modules_raw)
    db = validate_db(db_raw)
    output_dir = validate_output_dir(source_dir, output_raw, force=args.force, dry_run=args.dry_run)

    return CustomizeConfig(
        source_dir=source_dir,
        output_dir=output_dir,
        group_id=group_id,
        artifact_id=artifact_id,
        name=name,
        package=package,
        kept_optional_modules=kept_optional,
        db=db,
        dry_run=args.dry_run,
        force=args.force,
    )


def main(argv: list[str] | None = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)
    try:
        cfg = resolve_config(args)
        plan = build_plan(cfg)
        stats = execute_plan(plan)
    except ValueError as exc:
        print(f"参数错误: {exc}", file=sys.stderr)
        return 2
    except Exception as exc:  # pragma: no cover
        print(f"执行失败: {exc}", file=sys.stderr)
        return 1

    print(format_summary(plan, stats))
    return 0


if __name__ == "__main__":
    sys.exit(main())
