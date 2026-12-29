package com.mugsun.boot.db;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V18 主库六方言与 T5 埋点库双方言 DBA 性能索引迁移守卫：
 * 校验索引覆盖完整性、索引名长度 <= 30（兼容 Oracle/DM8）、软删唯一索引方言语法（MySQL 双括号 CASE WHEN、
 * DM/Oracle 单层 CASE WHEN 与 PL/SQL 幂等 DROP、SQL Server IF NOT EXISTS + GO、openGauss 禁 ADD COLUMN IF NOT EXISTS）。
 */
class DbaPerfIndexMigrationGuardTest {

	private static final String V18 = "V18__dba_perf_indexes.sql";
	private static final String T5 = "T5__track_perf_indexes.sql";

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

	private static final List<String> REQUIRED_V18_INDEXES = List.of(
		// Warm-Flow 6 表 12 索引
		"idx_flow_def_code_pub", "idx_flow_node_def_code", "idx_flow_skip_def_now",
		"idx_flow_inst_creator", "idx_flow_inst_def", "idx_flow_inst_tenant_st", "idx_flow_inst_biz",
		"idx_flow_task_inst", "idx_flow_task_tenant_id",
		"idx_flow_his_inst", "idx_flow_his_approver", "idx_flow_his_tenant_time",
		"idx_flow_user_proc_type",
		// 鉴权 / RBAC / 开放平台
		"uk_api_key_access_key", "idx_api_key_tenant_id", "idx_api_key_log_tenant_key", "idx_api_key_log_time",
		"idx_sms_code_phone_exp", "uk_role_tenant_code", "idx_menu_parent_sort",
		"uk_role_api_scope", "uk_top_menu_menu", "uk_dict_biz_tenant_ck",
		"idx_user_oauth_user", "idx_dept_tenant_parent",
		"idx_oauth_log_t_cli_id", "idx_oauth_log_time", "idx_rate_limit_log_t_id", "idx_rate_limit_log_time",
		// 日志清理时间索引 / 审计 / 附件 / 反馈 / 通知
		"idx_oper_log_create_time", "idx_error_log_create_time", "idx_login_log_time", "idx_usual_log_create_time",
		"idx_data_audit_biz", "idx_data_audit_action_id", "idx_data_audit_create_time",
		"idx_attach_tenant_id", "idx_feedback_user_id", "idx_feedback_attach",
		"idx_notice_scope_cover", "idx_notify_record_time",
		// AI 域高频外键与配额唯一约束
		"uk_ai_quota_tenant_period", "idx_ai_kb_seg_asset", "idx_ai_message_sess_id",
		"idx_ai_app_run_t_app_id", "idx_ai_app_tenant_id", "idx_ai_kb_tenant_id",
		"idx_ai_ds_tenant_id", "idx_ai_mcp_tenant_id", "idx_ai_dataset_tenant_id"
	);

	private static final List<String> SOFT_DELETE_UNIQUES = List.of(
		"uk_api_key_access_key", "uk_role_tenant_code", "uk_role_api_scope",
		"uk_top_menu_menu", "uk_dict_biz_tenant_ck", "uk_ai_quota_tenant_period"
	);

	private static final List<String> DROPPED_REDUNDANT_INDEXES = List.of(
		"idx_help_binding_route", "idx_role_dept_role", "idx_error_log_status", "idx_api_log_slow"
	);

	private static final List<String> REQUIRED_T5_INDEXES = List.of(
		"idx_track_dedup_received", "idx_track_replay_time", "idx_track_session_time"
	);

	private static final Pattern INDEX_NAME_PATTERN = Pattern.compile(
		"(?i)CREATE\\s+(?:UNIQUE\\s+)?INDEX\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?([a-zA-Z0-9_]+)");

	/** 解析 CREATE [UNIQUE] INDEX 索引名、表名、列清单与可选 WHERE 过滤条件（用于防重复索引守卫） */
	private static final Pattern INDEX_DEF_PATTERN = Pattern.compile(
		"(?is)CREATE\\s+(?:UNIQUE\\s+)?INDEX\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?(?:\\w+\\.)?\"?(\\w+)\"?\\s+ON\\s+(?:\\w+\\.)?\"?(\\w+)\"?\\s*\\(([^;]+?)\\)\\s*(WHERE\\s+[^;]+)?;");

	@Test
	@DisplayName("主库六方言 V18__dba_perf_indexes.sql 齐全、同义、命名 <= 30 字符且严守各方言语法铁律")
	void allSixMainDialectsHaveValidV18DbaPerfIndexes() throws IOException {
		Path root = findRepoRoot();
		List<String> violations = new ArrayList<>();

		for (String relDir : MAIN_DIRS) {
			Path file = root.resolve(relDir).resolve(V18);
			assertThat(file).as("缺少迁移文件 " + relDir + "/" + V18).isRegularFile();
			String sql = Files.readString(file, StandardCharsets.UTF_8);
			String codeOnly = stripComments(sql);

			// 1) Warm-Flow del_flag 空值归零
			for (String flowTable : List.of("flow_definition", "flow_node", "flow_skip",
				"flow_instance", "flow_task", "flow_his_task", "flow_user")) {
				if (!Pattern.compile("(?i)UPDATE\\s+" + flowTable + "\\s+SET\\s+del_flag\\s*=\\s*'0'\\s+WHERE\\s+del_flag\\s+IS\\s+NULL")
					.matcher(codeOnly).find()) {
					violations.add(relDir + "/" + V18 + " 缺少 " + flowTable + " del_flag 空值归零");
				}
			}

			// 2) 全部必需索引声明 + 长度 <= 30；idx_notify_retry_pending 仅在支持部分索引的 PG / SQL Server 创建
			//    （其余四方言复用 V1 的 idx_notify_record_retry，避免 DM8 [-3219] / Oracle ORA-01408 冲突与冗余）
			for (String idx : REQUIRED_V18_INDEXES) {
				if (!codeOnly.contains(idx)) {
					violations.add(relDir + "/" + V18 + " 缺少索引 " + idx);
				}
			}
			boolean supportsPartialIndex = relDir.endsWith("migration") || relDir.endsWith("migration-sqlserver");
			if (supportsPartialIndex) {
				if (!codeOnly.contains("idx_notify_retry_pending")) {
					violations.add(relDir + "/" + V18 + " 缺少部分索引 idx_notify_retry_pending");
				}
				if (!codeOnly.contains("DROP INDEX") || !codeOnly.contains("idx_notify_record_retry")) {
					violations.add(relDir + "/" + V18 + " 部分索引替代后应回收全表索引 idx_notify_record_retry");
				}
			} else if (codeOnly.contains("idx_notify_retry_pending")) {
				violations.add(relDir + "/" + V18 + " 不支持部分索引的方言不应重复创建 idx_notify_retry_pending（与 V1 idx_notify_record_retry 同列冲突）");
			}
			Matcher im = INDEX_NAME_PATTERN.matcher(codeOnly);
			while (im.find()) {
				String name = im.group(1);
				if (name.length() > 30) {
					violations.add(relDir + "/" + V18 + " 索引名超 30 字符：" + name + " (" + name.length() + ")");
				}
			}

			// 3) 回收 4 个严格冗余索引
			for (String dropIdx : DROPPED_REDUNDANT_INDEXES) {
				if (!codeOnly.contains("DROP INDEX") || !codeOnly.contains(dropIdx)) {
					violations.add(relDir + "/" + V18 + " 缺少回收冗余索引 " + dropIdx);
				}
			}

			// 4) 方言专项语法校验
			if (relDir.endsWith("migration-mysql")) {
				for (String uk : SOFT_DELETE_UNIQUES) {
					if (!Pattern.compile("(?is)CREATE\\s+UNIQUE\\s+INDEX\\s+" + uk + "\\s+ON\\s+\\w+\\s*\\(\\s*\\(CASE\\s+WHEN\\s+is_deleted\\s*=\\s*0").matcher(codeOnly).find()) {
						violations.add(relDir + "/" + V18 + " MySQL 软删唯一索引 " + uk + " 必须采用双层括号 ((CASE WHEN is_deleted = 0 ...))");
					}
				}
				if (codeOnly.toUpperCase().contains("IF NOT EXISTS")) {
					violations.add(relDir + "/" + V18 + " MySQL 不支持 CREATE INDEX IF NOT EXISTS");
				}
			} else if (relDir.endsWith("migration-dm") || relDir.endsWith("migration-oracle")) {
				for (String uk : SOFT_DELETE_UNIQUES) {
					if (!Pattern.compile("(?is)CREATE\\s+UNIQUE\\s+INDEX\\s+" + uk + "\\s+ON\\s+\\w+\\s*\\(\\s*CASE\\s+WHEN\\s+is_deleted\\s*=\\s*0").matcher(codeOnly).find()) {
						violations.add(relDir + "/" + V18 + " DM/Oracle 软删唯一索引 " + uk + " 必须采用单层 CASE WHEN");
					}
				}
				if (!codeOnly.contains("EXECUTE IMMEDIATE 'DROP INDEX")) {
					violations.add(relDir + "/" + V18 + " DM/Oracle 删除索引必须使用 PL/SQL EXECUTE IMMEDIATE 幂等块");
				}
			} else if (relDir.endsWith("migration-sqlserver")) {
				if (!codeOnly.contains("IF NOT EXISTS (SELECT 1 FROM sys.indexes") || !codeOnly.contains("\nGO")) {
					violations.add(relDir + "/" + V18 + " SQL Server 迁移必须使用 IF NOT EXISTS + GO 批分隔");
				}
			} else if (relDir.endsWith("migration-og")) {
				if (Pattern.compile("(?i)ADD\\s+COLUMN\\s+IF\\s+NOT\\s+EXISTS").matcher(codeOnly).find()) {
					violations.add(relDir + "/" + V18 + " openGauss 禁止 ADD COLUMN IF NOT EXISTS");
				}
			}
		}

		assertThat(violations).isEmpty();
	}

	@Test
	@DisplayName("主库六方言 V18 不得与 V1__baseline.sql 或自身产生同表同列序重复索引（防 DM8 [-3219] / Oracle ORA-01408）")
	void v18NeverDuplicatesV1IndexColumnListInSameDialect() throws IOException {
		Path root = findRepoRoot();
		List<String> violations = new ArrayList<>();

		for (String relDir : MAIN_DIRS) {
			Path v1File = root.resolve(relDir).resolve("V1__baseline.sql");
			Path v18File = root.resolve(relDir).resolve(V18);
			String v1Sql = stripComments(Files.readString(v1File, StandardCharsets.UTF_8));
			String v18Sql = stripComments(Files.readString(v18File, StandardCharsets.UTF_8));

			java.util.Map<String, String> existing = new java.util.LinkedHashMap<>();
			Matcher m1 = INDEX_DEF_PATTERN.matcher(v1Sql);
			while (m1.find()) {
				String key = normalizedIndexSignature(m1.group(2), m1.group(3), m1.group(4));
				existing.putIfAbsent(key, "V1:" + m1.group(1));
			}

			Matcher m18 = INDEX_DEF_PATTERN.matcher(v18Sql);
			while (m18.find()) {
				String idxName = m18.group(1);
				String key = normalizedIndexSignature(m18.group(2), m18.group(3), m18.group(4));
				String prev = existing.putIfAbsent(key, "V18:" + idxName);
				if (prev != null) {
					violations.add(relDir + "/" + V18 + " 索引 " + idxName + " 与 " + prev + " 同表同列冲突：" + key);
				}
			}
		}

		assertThat(violations).isEmpty();
	}

	private static String normalizedIndexSignature(String table, String cols, String whereClause) {
		String normTable = table.replaceAll("[\"`\\[\\]]", "").trim().toLowerCase(java.util.Locale.ROOT);
		// Oracle/DM [-3219] / ORA-01408 仅按列序判重（忽略 ASC/DESC 与标识符引号），WHERE 条件不同（部分索引）除外
		String[] parts = cols.split(",");
		List<String> normCols = new ArrayList<>(parts.length);
		for (String p : parts) {
			String cleaned = p.replaceAll("[\"`\\[\\]]", "")
				.replaceAll("(?i)\\b(asc|desc|nulls\\s+first|nulls\\s+last)\\b", "")
				.replaceAll("\\s+", " ")
				.trim()
				.toLowerCase(java.util.Locale.ROOT);
			normCols.add(cleaned);
		}
		String normWhere = whereClause == null ? "" : whereClause.replaceAll("\\s+", " ").trim().toLowerCase(java.util.Locale.ROOT);
		return normTable + "(" + String.join(", ", normCols) + ")" + (normWhere.isEmpty() ? "" : " " + normWhere);
	}

	@Test
	@DisplayName("埋点库双方言 T5__track_perf_indexes.sql 齐全且索引名 <= 30 字符")
	void trackDialectsHaveValidT5PerfIndexes() throws IOException {
		Path root = findRepoRoot();
		for (String relDir : TRACK_DIRS) {
			Path file = root.resolve(relDir).resolve(T5);
			assertThat(file).as("缺少埋点迁移文件 " + relDir + "/" + T5).isRegularFile();
			String codeOnly = stripComments(Files.readString(file, StandardCharsets.UTF_8));
			for (String idx : REQUIRED_T5_INDEXES) {
				assertThat(codeOnly).as(relDir + "/" + T5 + " 缺少索引 " + idx).contains(idx);
				assertThat(idx.length()).isLessThanOrEqualTo(30);
			}
		}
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
