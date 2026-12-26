package com.mugsun.boot.security;

import com.mugsun.boot.db.MigrationBaseline;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 高频大表与安全唯一约束六方言索引守卫：确保全部 6 套方言单基线 {@code V1__baseline.sql}
 * 均包含高频分页复合索引、岗位唯一约束、日志时间索引、千万级压测复合索引以及用户盲索引/MFA 索引，
 * 且每条索引均位于对应 {@code CREATE TABLE}（以及所需列 {@code ALTER TABLE}）之后。
 */
class HighVolumeIndexGuardTest {

	private static final List<String> DIALECT_DIRS = List.of(
		"mugsun-boot-core/src/main/resources/db/migration",
		"mugsun-boot-core/src/main/resources/db/migration-dm",
		"mugsun-boot-core/src/main/resources/db/migration-og",
		"mugsun-boot-core/src/main/resources/db/migration-mysql",
		"mugsun-boot-core/src/main/resources/db/migration-oracle",
		"mugsun-boot-core/src/main/resources/db/migration-sqlserver"
	);

	/** 索引名 → 完整正则（匹配表与列清单），所有 6 方言 V1__baseline.sql 必须同步声明 */
	private static final Map<String, IndexSpec> REQUIRED_INDEXES = new LinkedHashMap<>();
	static {
		// 基础高频分页复合索引（11 项）
		addSimple("idx_user_tenant_del_id", "sys_user", "ON\\s+sys_user\\s*\\(\\s*tenant_id\\s*,\\s*is_deleted\\s*,\\s*id\\s+DESC\\s*\\)");
		addSimple("idx_user_tenant_dept_id", "sys_user", "ON\\s+sys_user\\s*\\(\\s*tenant_id\\s*,\\s*is_deleted\\s*,\\s*dept_id\\s*,\\s*id\\s+DESC\\s*\\)");
		addSimple("idx_oper_log_tenant_id", "sys_oper_log", "ON\\s+sys_oper_log\\s*\\(\\s*tenant_id\\s*,\\s*is_deleted\\s*,\\s*id\\s+DESC\\s*\\)");
		addSimple("idx_login_log_id", "sys_login_log", "ON\\s+sys_login_log\\s*\\(\\s*is_deleted\\s*,\\s*id\\s+DESC\\s*\\)");
		addSimple("idx_login_log_tenant_del_id", "sys_login_log", "ON\\s+sys_login_log\\s*\\(\\s*tenant_id\\s*,\\s*is_deleted\\s*,\\s*id\\s+DESC\\s*\\)");
		addSimple("idx_api_log_tenant_id", "sys_api_log", "ON\\s+sys_api_log\\s*\\(\\s*tenant_id\\s*,\\s*is_deleted\\s*,\\s*id\\s+DESC\\s*\\)");
		addSimple("idx_error_log_tenant_del_id", "sys_error_log", "ON\\s+sys_error_log\\s*\\(\\s*tenant_id\\s*,\\s*is_deleted\\s*,\\s*id\\s+DESC\\s*\\)");
		addSimple("idx_usual_log_tenant_del_id", "sys_usual_log", "ON\\s+sys_usual_log\\s*\\(\\s*tenant_id\\s*,\\s*is_deleted\\s*,\\s*id\\s+DESC\\s*\\)");
		addSimple("idx_data_audit_del_id", "sys_data_audit", "ON\\s+sys_data_audit\\s*\\(\\s*is_deleted\\s*,\\s*id\\s+DESC\\s*\\)");
		addSimple("idx_message_user_del_id", "sys_message_user", "ON\\s+sys_message_user\\s*\\(\\s*user_id\\s*,\\s*is_deleted\\s*,\\s*id\\s+DESC\\s*\\)");
		addSimple("idx_notify_record_tenant_id", "sys_notify_record", "ON\\s+sys_notify_record\\s*\\(\\s*tenant_id\\s*,\\s*id\\s+DESC\\s*\\)");

		// 原 V18：岗位编码租户内软删除唯一索引
		REQUIRED_INDEXES.put("uk_sys_post_tenant_code", new IndexSpec(
			"sys_post",
			Pattern.compile(
				"CREATE\\s+UNIQUE\\s+INDEX\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?uk_sys_post_tenant_code\\s+ON\\s+sys_post\\s*\\([^;]*tenant_id[^;]*post_code[^;]*\\)",
				Pattern.CASE_INSENSITIVE | Pattern.DOTALL)
		));

		// 原 V19：高流量日志时间区间与操作人复合索引（3 项）
		addSimple("idx_oper_log_tenant_time", "sys_oper_log", "ON\\s+sys_oper_log\\s*\\(\\s*tenant_id\\s*,\\s*is_deleted\\s*,\\s*create_time\\s+DESC\\s*\\)");
		addSimple("idx_oper_log_tenant_operator", "sys_oper_log", "ON\\s+sys_oper_log\\s*\\(\\s*tenant_id\\s*,\\s*is_deleted\\s*,\\s*operator\\s*,\\s*id\\s+DESC\\s*\\)");
		addSimple("idx_login_log_tenant_time", "sys_login_log", "ON\\s+sys_login_log\\s*\\(\\s*tenant_id\\s*,\\s*is_deleted\\s*,\\s*login_time\\s+DESC\\s*\\)");

		// 原 V20：千万级压测复合索引（8 项）
		addSimple("idx_notice_tenant_top_id", "sys_notice", "ON\\s+sys_notice\\s*\\(\\s*tenant_id\\s*,\\s*is_deleted\\s*,\\s*is_top\\s+DESC\\s*,\\s*id\\s+DESC\\s*\\)");
		addSimple("idx_notice_tenant_top_rel", "sys_notice", "ON\\s+sys_notice\\s*\\(\\s*tenant_id\\s*,\\s*is_deleted\\s*,\\s*is_top\\s+DESC\\s*,\\s*release_time\\s+DESC\\s*,\\s*id\\s+DESC\\s*\\)");
		addSimple("idx_dept_tenant_del_sort", "sys_dept", "ON\\s+sys_dept\\s*\\(\\s*tenant_id\\s*,\\s*is_deleted\\s*,\\s*sort\\s*,\\s*id\\s*\\)");
		addSimple("idx_post_tenant_del_sort", "sys_post", "ON\\s+sys_post\\s*\\(\\s*tenant_id\\s*,\\s*is_deleted\\s*,\\s*sort\\s*,\\s*id\\s+DESC\\s*\\)");
		addSimple("idx_form_data_tenant_key_id", "sys_form_data", "ON\\s+sys_form_data\\s*\\(\\s*tenant_id\\s*,\\s*is_deleted\\s*,\\s*form_key\\s*,\\s*id\\s+DESC\\s*\\)");
		addSimple("idx_error_log_tenant_status_id", "sys_error_log", "ON\\s+sys_error_log\\s*\\(\\s*tenant_id\\s*,\\s*is_deleted\\s*,\\s*status\\s*,\\s*id\\s+DESC\\s*\\)");
		addSimple("idx_api_log_tenant_slow_id", "sys_api_log", "ON\\s+sys_api_log\\s*\\(\\s*tenant_id\\s*,\\s*is_deleted\\s*,\\s*slow\\s*,\\s*id\\s+DESC\\s*\\)");
		addSimple("idx_api_log_tenant_time", "sys_api_log", "ON\\s+sys_api_log\\s*\\(\\s*tenant_id\\s*,\\s*is_deleted\\s*,\\s*create_time\\s+DESC\\s*\\)");

		// 原 V21：盲索引查询索引（2 项）与 sys_user_mfa 索引（2 项）
		addSimple("idx_user_tenant_id_card_hash", "sys_user", "ON\\s+sys_user\\s*\\(\\s*tenant_id\\s*,\\s*is_deleted\\s*,\\s*id_card_hash\\s*\\)");
		addSimple("idx_user_tenant_phone_hash", "sys_user", "ON\\s+sys_user\\s*\\(\\s*tenant_id\\s*,\\s*is_deleted\\s*,\\s*phone_hash\\s*\\)");
		REQUIRED_INDEXES.put("uk_user_mfa_user_type/idx_user_mfa_user_type", new IndexSpec(
			"sys_user_mfa",
			Pattern.compile(
				"CREATE\\s+(?:UNIQUE\\s+)?INDEX\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?(?:uk_user_mfa_user_type|idx_user_mfa_user_type)\\s+ON\\s+sys_user_mfa\\s*\\([^;]*user_id[^;]*mfa_type[^;]*\\)",
				Pattern.CASE_INSENSITIVE | Pattern.DOTALL)
		));
		addSimple("idx_user_mfa_tenant_user", "sys_user_mfa", "ON\\s+sys_user_mfa\\s*\\(\\s*tenant_id\\s*,\\s*user_id\\s*,\\s*is_deleted\\s*\\)");
	}

	private record IndexSpec(String table, Pattern pattern) {}

	private static void addSimple(String name, String table, String onClause) {
		REQUIRED_INDEXES.put(name, new IndexSpec(
			table,
			Pattern.compile(
				"CREATE\\s+INDEX\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?" + Pattern.quote(name) + "\\s+" + onClause,
				Pattern.CASE_INSENSITIVE)
		));
	}

	@Test
	void allSixDialectsDeclareAllRequiredIndexesAfterCreateTableInSingleBaseline() throws IOException {
		Path repoRoot = findRepoRoot();
		List<String> missing = new ArrayList<>();

		for (String dir : DIALECT_DIRS) {
			Path file = repoRoot.resolve(dir).resolve(MigrationBaseline.MAIN);
			String rel = dir + "/" + MigrationBaseline.MAIN;
			assertThat(file).as(rel + " 应存在").isRegularFile();
			String sql = Files.readString(file);

			for (Map.Entry<String, IndexSpec> entry : REQUIRED_INDEXES.entrySet()) {
				String idxName = entry.getKey();
				IndexSpec spec = entry.getValue();
				Matcher idxMatcher = spec.pattern().matcher(sql);
				if (!idxMatcher.find()) {
					missing.add(rel + " 缺少索引 " + idxName);
					continue;
				}
				Matcher createTable = Pattern.compile(
					"CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?" + Pattern.quote(spec.table()) + "\\b",
					Pattern.CASE_INSENSITIVE).matcher(sql);
				if (!createTable.find() || createTable.start() >= idxMatcher.start()) {
					missing.add(rel + " 索引 " + idxName + " 出现在 CREATE TABLE " + spec.table() + " 之前");
				}
				if ("idx_form_data_tenant_key_id".equals(idxName)) {
					Matcher addTenant = Pattern.compile(
						"ALTER\\s+TABLE\\s+sys_form_data\\s+ADD\\s+(?:COLUMN\\s+)?(?:IF\\s+NOT\\s+EXISTS\\s+)?tenant_id\\b",
						Pattern.CASE_INSENSITIVE).matcher(sql);
					if (!addTenant.find() || addTenant.start() >= idxMatcher.start()) {
						missing.add(rel + " idx_form_data_tenant_key_id 必须位于 sys_form_data 加 tenant_id 列之后");
					}
				}
			}
		}

		assertThat(missing)
			.as("全部高频/唯一/压测/盲索引/MFA 索引必须在六套方言 V1__baseline.sql 同步声明且顺序正确")
			.isEmpty();
	}

	private static Path findRepoRoot() {
		Path dir = Path.of("").toAbsolutePath();
		while (dir != null) {
			if (Files.isDirectory(dir.resolve("mugsun-boot-core"))) {
				return dir;
			}
			dir = dir.getParent();
		}
		throw new IllegalStateException("找不到 mugsun-boot 仓库根目录");
	}
}
