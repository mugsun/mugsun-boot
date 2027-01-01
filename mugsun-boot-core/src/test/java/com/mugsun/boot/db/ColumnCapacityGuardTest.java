package com.mugsun.boot.db;

import com.mugsun.boot.common.crypto.Sm4Util;
import com.mugsun.boot.security.KdfBoundedPasswordEncoder;
import net.sf.jsqlparser.statement.alter.AlterOperation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 迁移守卫：校验 Argon2id 口令哈希与 SM4-GCM 密文长度均在 {@code VARCHAR(255)} 之内，
 * 且全部六套方言的 {@code V1__baseline.sql} 在 {@code CREATE TABLE} 定义中已直接将
 * 5 个口令/密文列声明为宽度 {@code >= 255} 且 {@code NOT NULL}，同时校验 Oracle 基线
 * 零 {@code DEFAULT '' NOT NULL} 与零 {@code MODIFY ... NOT NULL}（防 ORA-01400/ORA-01442）。
 */
class ColumnCapacityGuardTest {

	private static final List<String[]> TARGET_COLUMNS = List.of(
		new String[]{"sys_user", "password"},
		new String[]{"sys_password_log", "password"},
		new String[]{"ai_secret", "secret_key"},
		new String[]{"sys_api_key", "secret_key"},
		new String[]{"sys_oauth_client", "client_secret"}
	);

	private static final List<String[]> DIALECTS = List.of(
		new String[]{"migration", "PG", "VARCHAR"},
		new String[]{"migration-mysql", "MySQL", "VARCHAR"},
		new String[]{"migration-dm", "DM8", "VARCHAR"},
		new String[]{"migration-og", "openGauss", "VARCHAR"},
		new String[]{"migration-oracle", "Oracle", "VARCHAR2"},
		new String[]{"migration-sqlserver", "SQLServer", "NVARCHAR"}
	);

	@Test
	@DisplayName("Argon2id 口令哈希（含 {argon2} 前缀）与 SM4-GCM 密钥密文超过旧列宽且均 <= 255")
	void argon2AndSm4GcmCiphertextsFitWithin255() throws Exception {
		KdfBoundedPasswordEncoder kdf = new KdfBoundedPasswordEncoder();
		PasswordEncoder delegating = new DelegatingPasswordEncoder("argon2", Map.of("argon2", kdf));
		String encoded = delegating.encode("Admin@2026#StrongPass");
		assertThat(encoded).startsWith("{argon2}$argon2id$");
		assertThat(encoded.length())
			.as("Argon2id 哈希长度超过历史 VARCHAR(100) 且必须落在 VARCHAR(255) 内")
			.isGreaterThan(100)
			.isLessThanOrEqualTo(255);

		Method init = Sm4Util.class.getDeclaredMethod("init", String.class);
		init.setAccessible(true);
		init.invoke(null, "0123456789abcdef0123456789abcdef");

		String cipher48 = Sm4Util.encrypt("sk-".repeat(16));
		assertThat(cipher48).startsWith(Sm4Util.GCM_PREFIX);
		assertThat(cipher48.length())
			.as("48 字符密钥的 SM4-GCM 密文超过历史 VARCHAR(64) 且必须落在 VARCHAR(255) 内")
			.isGreaterThan(64)
			.isLessThanOrEqualTo(255);

		String cipher128 = Sm4Util.encrypt("k".repeat(128));
		assertThat(cipher128.length())
			.as("128 字符密钥的 SM4-GCM 密文必须落在 VARCHAR(255) 内")
			.isLessThanOrEqualTo(255);
	}

	@Test
	@DisplayName("全部六套方言 V1__baseline.sql 的 CREATE TABLE 均直接声明 5 个口令/密钥列宽度 >= 255 且 NOT NULL")
	void allSixDialectsDeclareAtLeast255AndNotNullInBaselineCreateTable() {
		for (String[] dialect : DIALECTS) {
			var fields = baseline(dialect[0]).fields();
			for (String[] target : TARGET_COLUMNS) {
				String key = target[0] + "." + target[1];
				assertThat(fields).filteredOn(field -> field.operation() == null && field.key().equals(key))
					.as(dialect[1] + " CREATE TABLE " + key).singleElement().satisfies(field -> {
						assertThat(field.typeName()).isEqualToIgnoringCase(dialect[2]);
						assertThat(field.wideEnough()).isTrue();
						assertThat(field.required()).isTrue();
					});
			}
		}
	}

	private static SqlAstMigrationHelper.Script baseline(String dir) {
		return SqlAstMigrationHelper.migrations().stream()
			.filter(m -> !m.track() && m.dialect().equals(dir) && m.script().source().endsWith(MigrationBaseline.MAIN))
			.findFirst().orElseThrow().script();
	}

	@Test
	@DisplayName("Oracle V1__baseline.sql 禁止 DEFAULT '' NOT NULL 与 MODIFY 重复声明 NOT NULL")
	void oracleBaselineForbidsEmptyStringDefaultNotNullAndDuplicateModifyNotNull() {
		var fields = baseline("migration-oracle").fields();
		assertThat(fields).as("Oracle 将空串视作 NULL，防 ORA-01400")
			.noneMatch(field -> field.required() && field.emptyDefault());
		assertThat(fields).as("Oracle MODIFY 扩宽已有 NOT NULL 列不得重复声明 NOT NULL，防 ORA-01442")
			.noneMatch(field -> field.operation() == AlterOperation.MODIFY && field.required());
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"NOT NULL DEFAULT '',", "NOT NULL DEFAULT ''\n)", "NOT NULL DEFAULT '';",
		"NOT NULL DEFAULT '')", "not null default ''", "DEFAULT '' NOT NULL,", "NOT NULL\n  DEFAULT '',"
	})
	void rejectsOracleEmptyDefaultOnRequiredColumn(String clause) {
		assertThat(hasOracleEmptyDefaultNotNull(createColumn(clause))).isTrue();
	}

	@Test
	void rejectsOracleEmptyDefaultOnAddedColumn() {
		assertThat(hasOracleEmptyDefaultNotNull("ALTER TABLE t ADD c VARCHAR2(64) NOT NULL DEFAULT '';")).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = {"NOT NULL DEFAULT '0',", "DEFAULT '',", "NOT NULL DEFAULT '''',"})
	void allowsOracleNullableOrNonEmptyDefault(String clause) {
		assertThat(hasOracleEmptyDefaultNotNull(createColumn(clause))).isFalse();
	}

	private static boolean hasOracleEmptyDefaultNotNull(String sql) {
		return SqlAstMigrationHelper.parse("oracle", sql).fields().stream()
			.anyMatch(field -> field.required() && field.emptyDefault());
	}

	private static String createColumn(String clause) {
		return "CREATE TABLE t (c VARCHAR2(64) " + clause.replaceFirst("[,;)]$", "") + ")";
	}
}
