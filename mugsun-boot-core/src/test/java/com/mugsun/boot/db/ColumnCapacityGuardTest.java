package com.mugsun.boot.db;

import com.mugsun.boot.common.crypto.Sm4Util;
import com.mugsun.boot.security.KdfBoundedPasswordEncoder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 迁移守卫：校验 Argon2id 口令哈希与 SM4-GCM 密文长度均在 {@code VARCHAR(255)} 之内，
 * 且全部六套方言的 {@code V1__baseline.sql} 在 {@code CREATE TABLE} 定义中已直接将
 * 5 个口令/密文列声明为宽度 {@code >= 255} 且 {@code NOT NULL}，同时校验 Oracle 基线
 * 零 {@code DEFAULT '' NOT NULL} 与零 {@code MODIFY ... NOT NULL}（防 ORA-01400/ORA-01442）。
 */
class ColumnCapacityGuardTest {

	private static final Pattern ORACLE_EMPTY_DEFAULT_NOT_NULL = Pattern.compile(
		"\\b(?:DEFAULT\\s+''\\s+NOT\\s+NULL\\b|NOT\\s+NULL\\s+DEFAULT\\s+''(?!'))", Pattern.CASE_INSENSITIVE);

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
	void allSixDialectsDeclareAtLeast255AndNotNullInBaselineCreateTable() throws IOException {
		Path dbDir = locateDbDir();
		for (String[] dialect : DIALECTS) {
			String dir = dialect[0];
			String label = dialect[1];
			String typeName = dialect[2];
			Path file = dbDir.resolve(dir).resolve(MigrationBaseline.MAIN);
			assertThat(file).as(label + " 基线文件应存在").isRegularFile();
			String sql = stripLineComments(Files.readString(file, StandardCharsets.UTF_8));

			for (String[] tc : TARGET_COLUMNS) {
				String table = tc[0];
				String col = tc[1];
				String body = extractCreateTableBody(sql, table, label);
				Pattern colPattern = Pattern.compile(
					"(?im)^\\s*" + Pattern.quote(col) + "\\s+" + Pattern.quote(typeName) + "\\((\\d+)\\)\\s+NOT\\s+NULL\\b");
				Matcher cm = colPattern.matcher(body);
				assertThat(cm.find())
					.as(label + " CREATE TABLE " + table + " 缺少 " + col + " " + typeName + "(>=255) NOT NULL 定义")
					.isTrue();
				int width = Integer.parseInt(cm.group(1));
				assertThat(width)
					.as(label + " " + table + "." + col + " 列宽必须 >= 255")
					.isGreaterThanOrEqualTo(255);
			}
		}
	}

	@Test
	@DisplayName("Oracle V1__baseline.sql 禁止 DEFAULT '' NOT NULL 与 MODIFY 重复声明 NOT NULL")
	void oracleBaselineForbidsEmptyStringDefaultNotNullAndDuplicateModifyNotNull() throws IOException {
		Path file = locateDbDir().resolve("migration-oracle").resolve(MigrationBaseline.MAIN);
		assertThat(file).isRegularFile();
		String oracleSql = stripLineComments(Files.readString(file, StandardCharsets.UTF_8));

		assertThat(hasOracleEmptyDefaultNotNull(oracleSql))
			.as("Oracle 将 '' 视作 NULL，严禁 DEFAULT '' NOT NULL（插空串必炸 ORA-01400）")
			.isFalse();

		assertThat(oracleSql)
			.as("Oracle MODIFY 扩宽已有 NOT NULL 列不得重复写 NOT NULL（会触发 ORA-01442）")
			.doesNotMatch("(?is).*ALTER\\s+TABLE\\s+\\w+\\s+MODIFY\\s+\\w+\\s+VARCHAR2\\(\\d+\\)\\s+NOT\\s+NULL.*");
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"NOT NULL DEFAULT '',", "NOT NULL DEFAULT ''\n)", "NOT NULL DEFAULT '';",
		"NOT NULL DEFAULT '')", "not null default ''", "DEFAULT '' NOT NULL,", "NOT NULL\n  DEFAULT '',"
	})
	void rejectsOracleEmptyDefaultOnRequiredColumn(String clause) {
		assertThat(hasOracleEmptyDefaultNotNull("c VARCHAR2(64) " + clause)).isTrue();
	}

	@Test
	void rejectsOracleEmptyDefaultOnAddedColumn() {
		assertThat(hasOracleEmptyDefaultNotNull("ALTER TABLE t ADD c VARCHAR2(64) NOT NULL DEFAULT '';")).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = {"NOT NULL DEFAULT '0',", "DEFAULT '',", "NOT NULL DEFAULT '''',"})
	void allowsOracleNullableOrNonEmptyDefault(String clause) {
		assertThat(hasOracleEmptyDefaultNotNull("c VARCHAR2(64) " + clause)).isFalse();
	}

	private static boolean hasOracleEmptyDefaultNotNull(String sql) {
		return ORACLE_EMPTY_DEFAULT_NOT_NULL.matcher(sql).find();
	}

	private static String extractCreateTableBody(String sql, String table, String label) {
		Pattern p = Pattern.compile(
			"(?is)\\bCREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?" + Pattern.quote(table) + "\\s*\\((.*?)\\n\\)");
		Matcher m = p.matcher(sql);
		assertThat(m.find())
			.as(label + " 基线中未找到 CREATE TABLE " + table)
			.isTrue();
		return m.group(1);
	}

	private static String stripLineComments(String sql) {
		StringBuilder sb = new StringBuilder();
		for (String line : sql.split("\\R")) {
			String trimmed = line.stripLeading();
			if (!trimmed.startsWith("--")) {
				sb.append(line).append('\n');
			}
		}
		return sb.toString();
	}

	private static Path locateDbDir() {
		Path cur = Path.of("").toAbsolutePath().normalize();
		Path direct = cur.resolve("src/main/resources/db");
		if (Files.isDirectory(direct)) {
			return direct;
		}
		Path fromRoot = cur.resolve("mugsun-boot-core/src/main/resources/db");
		assertThat(fromRoot).isDirectory();
		return fromRoot;
	}
}
