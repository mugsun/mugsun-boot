package com.mugsun.boot.db;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 跨 7 数据库保留字守卫（PG / MySQL 8 / Oracle / SQL Server / DM8 / openGauss / KingbaseES）：
 * 解析主库全部 6 方言与埋点库全部 2 方言迁移脚本中的每一条 {@code CREATE TABLE} 与
 * {@code ALTER TABLE ... ADD [COLUMN]}，严禁自有表名或列名命中任一数据库保留字；
 * 仅显式放行第三方不可变表字段（{@code flow_user.type}、{@code undo_log.context}）。
 */
class SqlReservedWordGuardTest {

	private static final List<String> MAIN_DIRS = List.of(
		"mugsun-boot-core/src/main/resources/db/migration",
		"mugsun-boot-core/src/main/resources/db/migration-mysql",
		"mugsun-boot-core/src/main/resources/db/migration-dm",
		"mugsun-boot-core/src/main/resources/db/migration-og",
		"mugsun-boot-core/src/main/resources/db/migration-oracle",
		"mugsun-boot-core/src/main/resources/db/migration-sqlserver"
	);

	private static final List<String> TRACK_DIRS = List.of(
		"mugsun-boot-track/src/main/resources/db/track/migration",
		"mugsun-boot-track/src/main/resources/db/track/migration-mysql"
	);

	/** 仅允许第三方不可变表字段豁免（Warm-Flow / Seata） */
	private static final Set<String> ALLOWLIST = Set.of(
		"flow_user.type",
		"undo_log.context"
	);

	/** PG / MySQL 8 / Oracle / SQL Server / DM8 / openGauss / KingbaseES 严格保留字并集 */
	private static final Set<String> RESERVED_WORDS = Set.of(
		"size", "level", "access", "release", "domain", "type", "context", "user", "order", "group",
		"key", "value", "rank", "system", "describe", "condition", "uid", "mode", "resource", "comment",
		"session", "select", "table", "where", "from", "index", "check", "default", "primary", "foreign",
		"grant", "option", "trigger", "schema", "window", "groups", "rows", "row", "virtual", "generated",
		"lateral", "recursive", "lead", "lag", "match", "change", "separator", "spatial", "stored",
		"grouping", "cube", "empty", "member", "usage", "sensitive", "precision", "interval", "range",
		"explain", "show", "sql", "limit", "offset", "read", "write", "desc", "asc", "distinct", "union",
		"intersect", "except", "having", "into", "values", "update", "delete", "insert", "create", "drop",
		"alter", "rename", "truncate", "lock", "unlock", "audit", "file", "initial", "long", "maxextents",
		"minus", "number", "offline", "online", "pctfree", "prior", "raw", "rowid", "rownum", "share",
		"start", "successful", "synonym", "sysdate", "validate", "varchar", "varchar2", "whenever",
		"date", "time", "timestamp", "binary", "blob", "clob", "text", "int", "integer", "bigint",
		"smallint", "boolean", "float", "double", "decimal", "numeric", "char", "nchar", "nvarchar"
	);

	/** 用于区分列名（如 key VARCHAR(64)）与 MySQL 表内索引声明（KEY idx_x (col)） */
	private static final Set<String> SQL_DATA_TYPES = Set.of(
		"varchar", "varchar2", "nvarchar", "char", "nchar", "bpchar",
		"int", "int2", "int4", "int8", "integer", "bigint", "smallint", "tinyint", "mediumint",
		"number", "numeric", "decimal", "float", "float8", "double", "binary_double",
		"boolean", "bool", "bit", "text", "longtext", "mediumtext", "tinytext", "clob",
		"blob", "bytea", "varbinary", "binary",
		"timestamp", "timestamptz", "datetime", "datetime2", "date", "time",
		"json", "jsonb", "uuid", "serial", "bigserial"
	);

	private static final Set<String> TABLE_CONSTRAINT_STARTERS = Set.of(
		"constraint", "primary", "foreign", "unique", "check"
	);

	private static final Set<String> INLINE_INDEX_STARTERS = Set.of(
		"index", "key", "fulltext", "spatial"
	);

	private static final Pattern CREATE_TABLE = Pattern.compile(
		"(?i)\\bCREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?(?:[\\w\"`\\[\\]]+\\.)?[\"`\\[]?([a-zA-Z_]\\w*)[\"`\\]]?\\s*\\(");

	private static final Pattern ALTER_ADD_COL = Pattern.compile(
		"(?i)\\bALTER\\s+TABLE\\s+(?:[\\w\"`\\[\\]]+\\.)?[\"`\\[]?([a-zA-Z_]\\w*)[\"`\\]]?\\s+ADD\\s+(?:(COLUMN)\\s+)?(?:IF\\s+NOT\\s+EXISTS\\s+)?[\"`\\[]?([a-zA-Z_]\\w*)[\"`\\]]?\\s+([a-zA-Z_]\\w*)?");

	private static final Pattern FIRST_IDENT = Pattern.compile(
		"^[\"`\\[]?([a-zA-Z_]\\w*)[\"`\\]]?\\s+(.*)", Pattern.DOTALL);

	private static final Pattern NEXT_TOKEN = Pattern.compile(
		"^([a-zA-Z_]\\w*)");

	@Test
	@DisplayName("主库 6 方言与埋点库 2 方言的全部表名/列名均零未豁免保留字冲突")
	void allMigrationSqlHaveZeroUnallowlistedReservedWords() throws IOException {
		Path root = findRepoRoot();
		List<String> violations = new ArrayList<>();

		for (String relDir : MAIN_DIRS) {
			int tables = scanDir(root, relDir, violations);
			assertThat(tables)
				.as(relDir + " 应至少解析到 100 张主库表（防解析器静默空转）")
				.isGreaterThanOrEqualTo(100);
		}
		for (String relDir : TRACK_DIRS) {
			int tables = scanDir(root, relDir, violations);
			assertThat(tables)
				.as(relDir + " 应至少解析到 17 张埋点库表（防解析器静默空转）")
				.isGreaterThanOrEqualTo(17);
		}

		assertThat(violations)
			.as("发现未豁免的跨库保留字表名或列名（禁止靠双引号/反引号硬扛，请改安全业务列名）")
			.isEmpty();
	}

	@Test
	@DisplayName("反证夹具：未豁免的 CREATE TABLE / ALTER TABLE 保留字表名与列名一律拦截，白名单两项放行")
	void guardRejectsUnallowlistedReservedWordsAndAllowsThirdPartyAllowlist(@TempDir Path tmp) throws IOException {
		Path sample = tmp.resolve("V99__bad.sql");
		String badSql = """
			-- 注释里的 size / level / release 不应误报
			/* 块注释里的 domain / access 也不应误报 */
			CREATE TABLE flow_user (
			    id BIGINT PRIMARY KEY,
			    "TYPE" CHAR(1) NOT NULL
			);
			CREATE TABLE undo_log (
			    id BIGINT PRIMARY KEY,
			    context VARCHAR(128) NOT NULL
			);
			CREATE TABLE demo_doc (
			    id BIGINT PRIMARY KEY,
			    size BIGINT,
			    "LEVEL" INT NOT NULL,
			    `release` VARCHAR(32) NOT NULL,
			    key VARCHAR(64),
			    KEY idx_demo_doc_id (id)
			);
			ALTER TABLE demo_doc ADD COLUMN access VARCHAR(16);
			ALTER TABLE demo_doc ADD domain VARCHAR(128);
			ALTER TABLE demo_doc ADD CONSTRAINT uk_demo_doc UNIQUE (id);
			CREATE TABLE "order" (
			    id BIGINT PRIMARY KEY
			);
			""";
		Files.writeString(sample, badSql, StandardCharsets.UTF_8);

		List<String> violations = new ArrayList<>();
		int tables = scanSql("V99__bad.sql", badSql, violations);

		assertThat(tables).isEqualTo(4);
		assertThat(violations)
			.as("应精确捕获 7 处未豁免保留字违规，同时放行 flow_user.type、undo_log.context 与 MySQL inline KEY 索引")
			.hasSize(7);
		assertThat(violations).anySatisfy(v -> assertThat(v).contains("demo_doc.size"));
		assertThat(violations).anySatisfy(v -> assertThat(v).contains("demo_doc.level"));
		assertThat(violations).anySatisfy(v -> assertThat(v).contains("demo_doc.release"));
		assertThat(violations).anySatisfy(v -> assertThat(v).contains("demo_doc.key"));
		assertThat(violations).anySatisfy(v -> assertThat(v).contains("demo_doc.access"));
		assertThat(violations).anySatisfy(v -> assertThat(v).contains("demo_doc.domain"));
		assertThat(violations).anySatisfy(v -> assertThat(v).contains("table order"));
		assertThat(violations).noneSatisfy(v -> assertThat(v).contains("flow_user.type"));
		assertThat(violations).noneSatisfy(v -> assertThat(v).contains("undo_log.context"));
	}

	private static int scanDir(Path root, String relDir, List<String> violations) throws IOException {
		Path dir = root.resolve(relDir);
		assertThat(dir).as("迁移目录应存在: " + relDir).isDirectory();
		List<Path> files;
		try (Stream<Path> s = Files.list(dir)) {
			files = s.filter(Files::isRegularFile)
				.filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".sql"))
				.sorted()
				.toList();
		}
		assertThat(files).as(relDir + " 至少应有 1 份 .sql 文件").isNotEmpty();
		int totalTables = 0;
		for (Path file : files) {
			String rel = root.relativize(file).toString().replace('\\', '/');
			totalTables += scanSql(rel, Files.readString(file, StandardCharsets.UTF_8), violations);
		}
		return totalTables;
	}

	static int scanSql(String sourceName, String rawSql, List<String> violations) {
		String sql = stripComments(rawSql);
		int tableCount = 0;

		Matcher cm = CREATE_TABLE.matcher(sql);
		while (cm.find()) {
			String table = cm.group(1).toLowerCase(Locale.ROOT);
			tableCount++;
			if (RESERVED_WORDS.contains(table)) {
				violations.add(sourceName + " -> table " + table + " 命中跨库保留字");
			}
			int bodyStart = cm.end();
			int bodyEnd = findMatchingParen(sql, bodyStart);
			if (bodyEnd < 0) {
				violations.add(sourceName + " -> CREATE TABLE " + table + " 括号未闭合");
				continue;
			}
			String body = sql.substring(bodyStart, bodyEnd);
			for (String item : splitTopLevelCommas(body)) {
				String trimmed = item.trim();
				if (trimmed.isEmpty()) {
					continue;
				}
				Matcher fm = FIRST_IDENT.matcher(trimmed);
				if (!fm.find()) {
					continue;
				}
				String first = fm.group(1).toLowerCase(Locale.ROOT);
				String rest = fm.group(2).trim();
				if (TABLE_CONSTRAINT_STARTERS.contains(first)) {
					continue;
				}
				if (INLINE_INDEX_STARTERS.contains(first) && isInlineIndexClause(rest)) {
					continue;
				}
				checkColumn(sourceName, table, first, violations);
			}
		}

		Matcher am = ALTER_ADD_COL.matcher(sql);
		while (am.find()) {
			String table = am.group(1).toLowerCase(Locale.ROOT);
			boolean explicitColumn = am.group(2) != null;
			String col = am.group(3).toLowerCase(Locale.ROOT);
			String next = am.group(4) == null ? "" : am.group(4).toLowerCase(Locale.ROOT);
			if (!explicitColumn) {
				if (TABLE_CONSTRAINT_STARTERS.contains(col)) {
					continue;
				}
				if (INLINE_INDEX_STARTERS.contains(col) && !SQL_DATA_TYPES.contains(next)) {
					continue;
				}
			}
			checkColumn(sourceName, table, col, violations);
		}
		return tableCount;
	}

	private static boolean isInlineIndexClause(String rest) {
		if (rest.startsWith("(")) {
			return true;
		}
		Matcher nm = NEXT_TOKEN.matcher(rest);
		if (nm.find()) {
			String nextToken = nm.group(1).toLowerCase(Locale.ROOT);
			if (SQL_DATA_TYPES.contains(nextToken)) {
				return false;
			}
		}
		return rest.contains("(");
	}

	private static void checkColumn(String sourceName, String table, String col, List<String> violations) {
		if (!RESERVED_WORDS.contains(col)) {
			return;
		}
		String fq = table + "." + col;
		if (ALLOWLIST.contains(fq)) {
			return;
		}
		violations.add(sourceName + " -> " + fq + " 命中跨库保留字");
	}

	private static int findMatchingParen(String sql, int startAfterOpen) {
		int depth = 1;
		boolean inStr = false;
		int n = sql.length();
		for (int i = startAfterOpen; i < n; i++) {
			char ch = sql.charAt(i);
			if (inStr) {
				if (ch == '\'') {
					if (i + 1 < n && sql.charAt(i + 1) == '\'') {
						i++;
						continue;
					}
					inStr = false;
				}
			} else {
				if (ch == '\'') {
					inStr = true;
				} else if (ch == '(') {
					depth++;
				} else if (ch == ')') {
					depth--;
					if (depth == 0) {
						return i;
					}
				}
			}
		}
		return -1;
	}

	private static List<String> splitTopLevelCommas(String body) {
		List<String> out = new ArrayList<>();
		StringBuilder buf = new StringBuilder();
		int depth = 0;
		boolean inStr = false;
		int n = body.length();
		for (int i = 0; i < n; i++) {
			char ch = body.charAt(i);
			if (inStr) {
				buf.append(ch);
				if (ch == '\'') {
					if (i + 1 < n && body.charAt(i + 1) == '\'') {
						buf.append('\'');
						i++;
						continue;
					}
					inStr = false;
				}
			} else {
				if (ch == '\'') {
					inStr = true;
					buf.append(ch);
				} else if (ch == '(') {
					depth++;
					buf.append(ch);
				} else if (ch == ')') {
					depth--;
					buf.append(ch);
				} else if (ch == ',' && depth == 0) {
					out.add(buf.toString());
					buf.setLength(0);
				} else {
					buf.append(ch);
				}
			}
		}
		if (!buf.isEmpty()) {
			out.add(buf.toString());
		}
		return out;
	}

	private static String stripComments(String sql) {
		StringBuilder out = new StringBuilder(sql.length());
		int n = sql.length();
		int i = 0;
		while (i < n) {
			char ch = sql.charAt(i);
			if (ch == '\'') {
				int j = i + 1;
				while (j < n) {
					if (sql.charAt(j) == '\'') {
						if (j + 1 < n && sql.charAt(j + 1) == '\'') {
							j += 2;
							continue;
						}
						j++;
						break;
					}
					j++;
				}
				out.append(sql, i, j);
				i = j;
			} else if (ch == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
				int nl = sql.indexOf('\n', i + 2);
				if (nl < 0) {
					break;
				}
				out.append('\n');
				i = nl + 1;
			} else if (ch == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
				int end = sql.indexOf("*/", i + 2);
				out.append(' ');
				if (end < 0) {
					break;
				}
				i = end + 2;
			} else {
				out.append(ch);
				i++;
			}
		}
		return out.toString();
	}

	private static Path findRepoRoot() {
		Path dir = Path.of("").toAbsolutePath().normalize();
		while (dir != null) {
			if (Files.isDirectory(dir.resolve("mugsun-boot-core"))
				&& Files.isDirectory(dir.resolve("mugsun-boot-track"))) {
				return dir;
			}
			dir = dir.getParent();
		}
		throw new IllegalStateException("找不到 mugsun-boot 仓库根目录");
	}
}
