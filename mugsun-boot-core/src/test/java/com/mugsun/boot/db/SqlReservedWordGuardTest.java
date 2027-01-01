package com.mugsun.boot.db;

import net.sf.jsqlparser.statement.alter.AlterOperation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 跨 7 数据库保留字守卫（PG / MySQL 8 / Oracle / SQL Server / DM8 / openGauss / KingbaseES）：
 * 解析主库全部 6 方言与埋点库全部 2 方言迁移脚本中的每一条 {@code CREATE TABLE} 与
 * {@code ALTER TABLE ... ADD [COLUMN]}，严禁自有表名或列名命中任一数据库保留字；
 * 仅显式放行第三方不可变表字段（{@code flow_user.type}、{@code undo_log.context}）。
 */
class SqlReservedWordGuardTest {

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

	@Test
	@DisplayName("主库 6 方言与埋点库 2 方言的全部表名/列名均零未豁免保留字冲突")
	void allMigrationSqlHaveZeroUnallowlistedReservedWords() {
		List<String> violations = new ArrayList<>();
		for (var migration : SqlAstMigrationHelper.migrations()) {
			var script = migration.script();
			int tables = scan(script, violations);
			if (script.source().endsWith("__baseline.sql")) {
				assertThat(tables).as(script.source()).isGreaterThanOrEqualTo(migration.track() ? 17 : 100);
				if (!migration.track()) {
					// Seata 的 undo_log 由外部脚本提供，其豁免由下方第三方表夹具验证。
					assertThat(script.fields()).extracting(SqlAstMigrationHelper.Field::key)
						.contains("flow_user.type");
				}
			}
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

	@Test
	void rejectsSchemaQualifiedReservedTable() {
		List<String> violations = new ArrayList<>();
		assertThat(scanSql("s1", "CREATE TABLE dbo.[order] (id INT);", violations)).isEqualTo(1);
		assertThat(violations).singleElement().asString().contains("table order");
	}

	@Test
	void ignoresReservedTableInsideBlockComment() {
		List<String> violations = new ArrayList<>();
		assertThat(scanSql("s1", "/* CREATE TABLE \"order\" (id INT); */", violations)).isZero();
		assertThat(violations).isEmpty();
	}

	static int scanSql(String sourceName, String rawSql, List<String> violations) {
		return scan(SqlAstMigrationHelper.parse(sourceName, rawSql), violations);
	}

	static int scan(SqlAstMigrationHelper.Script script, List<String> violations) {
		for (var create : script.tables()) {
			checkTable(script.source(), create.getTable().getName(), violations);
		}
		for (var alter : script.alters()) {
			checkTable(script.source(), alter.getTable().getName(), violations);
			for (var action : alter.getAlterExpressions()) {
				if (action.getNewTableName() != null) {
					checkTable(script.source(), action.getNewTableName(), violations);
				}
				if (action.getOperation() == AlterOperation.RENAME && action.getColumnName() != null) {
					checkColumn(script.source(), SqlAstMigrationHelper.id(alter.getTable().getName()),
						SqlAstMigrationHelper.id(action.getColumnName()), violations);
				}
			}
		}
		for (var field : script.fields()) {
			checkColumn(script.source(), field.table(), field.name(), violations);
		}
		return script.tables().size();
	}

	private static void checkTable(String source, String identifier, List<String> violations) {
		String table = SqlAstMigrationHelper.id(identifier);
		if (RESERVED_WORDS.contains(table)) {
			violations.add(source + " -> table " + table + " 命中跨库保留字");
		}
	}

	private static void checkColumn(String source, String table, String column, List<String> violations) {
		String key = table + "." + column;
		if (RESERVED_WORDS.contains(column) && !ALLOWLIST.contains(key)) {
			violations.add(source + " -> " + key + " 命中跨库保留字");
		}
	}
}
