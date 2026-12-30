package com.mugsun.boot.db;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V19 六方言按租户分链审计表与索引迁移守卫：
 * 校验 6 方言同号齐全、关键列齐全、索引名 <= 30 字符、无重复索引、Oracle 零 DEFAULT '' NOT NULL 与 openGauss 禁语法。
 */
class V19TenantAuditChainMigrationGuardTest {

	private static final String V19 = "V19__tenant_audit_chain.sql";

	private static final List<String> MAIN_DIRS = List.of(
		"mugsun-boot-core/src/main/resources/db/migration",
		"mugsun-boot-core/src/main/resources/db/migration-mysql",
		"mugsun-boot-core/src/main/resources/db/migration-dm",
		"mugsun-boot-core/src/main/resources/db/migration-og",
		"mugsun-boot-core/src/main/resources/db/migration-oracle",
		"mugsun-boot-core/src/main/resources/db/migration-sqlserver"
	);

	private static final List<String> REQUIRED_COLUMNS = List.of(
		"tenant_id", "last_log_id", "last_hash", "chain_count", "anchor_log_id", "anchor_hash", "update_time"
	);

	private static final Pattern INDEX_DEF_PATTERN = Pattern.compile(
		"(?is)CREATE\\s+(?:UNIQUE\\s+)?INDEX\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?(?:\\w+\\.)?\"?(\\w+)\"?\\s+ON\\s+(?:\\w+\\.)?\"?(\\w+)\"?\\s*\\(([^;]+?)\\)\\s*(WHERE\\s+[^;]+)?;");

	@Test
	@DisplayName("主库六方言 V19__tenant_audit_chain.sql 齐全、同义且不与 V1/V18 重复索引")
	void allSixDialectsHaveValidV19TenantAuditChainMigration() throws IOException {
		Path root = findRepoRoot();
		List<String> violations = new ArrayList<>();

		for (String relDir : MAIN_DIRS) {
			Path v19File = root.resolve(relDir).resolve(V19);
			assertThat(v19File).as("缺少迁移文件 " + relDir + "/" + V19).isRegularFile();
			String codeOnly = stripComments(Files.readString(v19File, StandardCharsets.UTF_8));

			if (!codeOnly.contains("sys_oper_log_tenant_chain")) {
				violations.add(relDir + "/" + V19 + " 缺少 sys_oper_log_tenant_chain 建表语句");
			}
			for (String col : REQUIRED_COLUMNS) {
				if (!codeOnly.contains(col)) {
					violations.add(relDir + "/" + V19 + " 缺少列 " + col);
				}
			}
			if (!codeOnly.contains("idx_oper_log_tenant_chain_id")) {
				violations.add(relDir + "/" + V19 + " 缺少索引 idx_oper_log_tenant_chain_id");
			}
			assertThat("idx_oper_log_tenant_chain_id".length()).isLessThanOrEqualTo(30);

			if (relDir.endsWith("migration-mysql") && codeOnly.toUpperCase(Locale.ROOT).contains("CREATE INDEX IF NOT EXISTS")) {
				violations.add(relDir + "/" + V19 + " MySQL 不支持 CREATE INDEX IF NOT EXISTS");
			}
			if (relDir.endsWith("migration-oracle")
				&& (codeOnly.toUpperCase(Locale.ROOT).contains("DEFAULT '' NOT NULL")
					|| codeOnly.toUpperCase(Locale.ROOT).contains("NOT NULL DEFAULT"))) {
				violations.add(relDir + "/" + V19 + " Oracle 禁止 DEFAULT '' NOT NULL 或 NOT NULL DEFAULT 语序");
			}
			if (relDir.endsWith("migration-sqlserver") && !codeOnly.contains("\nGO")) {
				violations.add(relDir + "/" + V19 + " SQL Server 迁移必须使用 GO 批分隔");
			}
			if (relDir.endsWith("migration-og")
				&& Pattern.compile("(?i)ADD\\s+COLUMN\\s+IF\\s+NOT\\s+EXISTS").matcher(codeOnly).find()) {
				violations.add(relDir + "/" + V19 + " openGauss 禁止 ADD COLUMN IF NOT EXISTS");
			}

			// 校验与 V1 / V18 零同表同列重复索引
			Map<String, String> existing = new LinkedHashMap<>();
			for (String prevFile : List.of("V1__baseline.sql", "V18__dba_perf_indexes.sql")) {
				String prevSql = stripComments(Files.readString(root.resolve(relDir).resolve(prevFile), StandardCharsets.UTF_8));
				Matcher pm = INDEX_DEF_PATTERN.matcher(prevSql);
				while (pm.find()) {
					existing.putIfAbsent(normalizedIndexSignature(pm.group(2), pm.group(3), pm.group(4)), prevFile + ":" + pm.group(1));
				}
			}
			Matcher m19 = INDEX_DEF_PATTERN.matcher(codeOnly);
			int v19IndexCount = 0;
			while (m19.find()) {
				v19IndexCount++;
				String idxName = m19.group(1);
				if (idxName.length() > 30) {
					violations.add(relDir + "/" + V19 + " 索引名超 30 字符：" + idxName);
				}
				String key = normalizedIndexSignature(m19.group(2), m19.group(3), m19.group(4));
				String prev = existing.putIfAbsent(key, "V19:" + idxName);
				if (prev != null) {
					violations.add(relDir + "/" + V19 + " 索引 " + idxName + " 与 " + prev + " 同表同列冲突：" + key);
				}
			}
			if (v19IndexCount == 0) {
				violations.add(relDir + "/" + V19 + " 未解析到任何 CREATE INDEX 语句");
			}
		}

		assertThat(violations).isEmpty();
	}

	private static String normalizedIndexSignature(String table, String cols, String whereClause) {
		String normTable = table.replaceAll("[\"`\\[\\]]", "").trim().toLowerCase(Locale.ROOT);
		String[] parts = cols.split(",");
		List<String> normCols = new ArrayList<>(parts.length);
		for (String p : parts) {
			normCols.add(p.replaceAll("[\"`\\[\\]]", "")
				.replaceAll("(?i)\\b(asc|desc|nulls\\s+first|nulls\\s+last)\\b", "")
				.replaceAll("\\s+", " ")
				.trim()
				.toLowerCase(Locale.ROOT));
		}
		String normWhere = whereClause == null ? "" : whereClause.replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
		return normTable + "(" + String.join(", ", normCols) + ")" + (normWhere.isEmpty() ? "" : " " + normWhere);
	}

	private static String stripComments(String sql) {
		StringBuilder sb = new StringBuilder();
		for (String line : sql.split("\\R")) {
			int idx = line.indexOf("--");
			sb.append(idx < 0 ? line : line.substring(0, idx)).append('\n');
		}
		return sb.toString();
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
