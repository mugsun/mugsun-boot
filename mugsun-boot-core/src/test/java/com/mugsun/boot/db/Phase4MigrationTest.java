package com.mugsun.boot.db;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.*;

class Phase4MigrationTest {
	private static ClassPathResource migration(String directory) {
		return new ClassPathResource("db/" + directory + "/V21__phase4_security_ai_hardening.sql");
	}

	@ParameterizedTest
	@CsvSource({
		"migration, PostgreSQL, VARCHAR, TEXT",
		"migration-og, PostgreSQL, VARCHAR, TEXT",
		"migration-mysql, MySQL, VARCHAR, TEXT",
		"migration-oracle, Oracle, VARCHAR2, CLOB",
		"migration-dm, Oracle, VARCHAR, CLOB",
		"migration-sqlserver, MSSQLServer, NVARCHAR, NVARCHAR(MAX)"
	})
	void reservationDdlRoundTripsLongValuesInCompatibilityMode(String directory, String mode,
			String statusType, String textType) throws Exception {
		String sql = migration(directory).getContentAsString(StandardCharsets.UTF_8);
		int start = sql.indexOf("CREATE TABLE ai_quota_reservation");
		String table = sql.substring(start, sql.indexOf(");", start) + 2);
		assertThat(table).contains("reservation_status " + statusType + "(24) NOT NULL,",
			"quota_ids " + textType + ",", "settlement_payload " + textType + ",");
		int index = sql.indexOf("CREATE INDEX idx_ai_reservation_expiry", start);
		try (var source = new SingleConnectionDataSource("jdbc:h2:mem:;MODE=" + mode, true)) {
			var jdbc = new JdbcTemplate(source);
			jdbc.execute(table);
			jdbc.execute(sql.substring(index, sql.indexOf(';', index) + 1));
			String ids = "v1".repeat(400);
			String payload = "s1".repeat(2500);
			jdbc.update("""
				insert into ai_quota_reservation (id,tenant_id,request_id,reservation_status,estimated_tokens,
					estimated_amount,quota_ids,settlement_payload,expire_at,create_time,update_time)
				values (1,'s1','v1','PENDING_SETTLE',1,0,?,?,current_timestamp,current_timestamp,current_timestamp)
				""", ids, payload);
			assertThat(jdbc.queryForObject("select quota_ids from ai_quota_reservation", String.class)).isEqualTo(ids);
			assertThat(jdbc.queryForObject("select settlement_payload from ai_quota_reservation", String.class)).isEqualTo(payload);
			jdbc.update("update ai_quota_reservation set settlement_payload=?",
				ps -> ps.setNull(1, java.sql.Types.VARCHAR));
			assertThat(jdbc.queryForObject("select settlement_payload from ai_quota_reservation", String.class)).isNull();
		}
	}

	@Test
	void postgresScriptExecutesOnPopulatedH2Schema(@TempDir Path temp) throws Exception {
		try (var source = new SingleConnectionDataSource("jdbc:h2:mem:;MODE=PostgreSQL", true)) {
			var jdbc = new JdbcTemplate(source);
			H2Flyway.migrations(source, temp, "20").migrate();
			jdbc.update("insert into sys_user(id,username,password) values (1,'s1','v1')");
			jdbc.update("insert into sys_tenant_datasource(id,tenant_code,ds_url,ds_username,ds_password)"
				+ " values(1,'s1','https://api.example.test','v1','v1')");
			jdbc.update("insert into ai_quota(id,tenant_id,period,used_amount) values (1,'s1','day',0),(2,'v1','month',2)");
			jdbc.update("""
				insert into ai_bill(id,tenant_id,amount,call_time,is_deleted) values
				(1,'s1',0.001,current_timestamp,0),(2,'s1',5,current_timestamp,1),
				(3,'s1',2,dateadd('day',-2,current_timestamp),0)
				""");
			var flyway = H2Flyway.migrations(source, temp, "21");
			flyway.migrate();
			flyway.validate();
			assertThat(jdbc.queryForObject("select used_amount from ai_quota where id=1", BigDecimal.class))
				.isEqualTo(new BigDecimal("0.001000"));
			assertThat(jdbc.queryForObject("select used_amount from ai_quota where id=2", BigDecimal.class))
				.isEqualByComparingTo("2");
			assertThat(jdbc.queryForObject("select session_epoch from sys_user where id=1", Long.class)).isOne();
			assertThat(jdbc.queryForObject("select config_version from sys_tenant_datasource where id=1", Long.class)).isOne();
			String insert = "insert into sys_serial_number_segment (serial_code,period_key,max_id,step_size,update_time)"
				+ " values ('s1',?,1,1,current_timestamp)";
			jdbc.update(insert, "20240229");
			jdbc.update(insert, "20240301");
			assertThatThrownBy(() -> jdbc.update(insert, "20240229"))
				.isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
		}
	}

	@Test
	void sqlServerDefaultsMatchTheReleasedBaselineAndAreRestoredInOrder() throws Exception {
		String baseline = new ClassPathResource("db/migration-sqlserver/V1__baseline.sql")
			.getContentAsString(StandardCharsets.UTF_8).toUpperCase(Locale.ROOT);
		for (String table : List.of("AI_QUOTA", "AI_BILL", "AI_MESSAGE")) {
			int start = baseline.indexOf("CREATE TABLE " + table + " (");
			String ddl = baseline.substring(start, baseline.indexOf(");", start));
			var columns = ddl.lines().map(String::strip).filter(line -> line.matches("AMOUNT(_LIMIT)?\\s.*|USED_AMOUNT\\s.*"))
				.map(line -> line.replaceAll("\\s+", " ")).toList();
			if (table.equals("AI_QUOTA")) {
				assertThat(columns).containsExactly("AMOUNT_LIMIT NUMERIC(12,2),", "USED_AMOUNT NUMERIC(12,2) DEFAULT 0,");
			} else {
				assertThat(columns).containsExactly("AMOUNT NUMERIC(12,6),");
			}
		}
		String sql = migration("migration-sqlserver").getContentAsString(StandardCharsets.UTF_8)
			.toUpperCase(Locale.ROOT).replace("\r", "");
		assertThat(sql).containsSubsequence("FROM SYS.DEFAULT_CONSTRAINTS", "DC.PARENT_COLUMN_ID",
			"OBJECT_ID(N'AI_QUOTA')", "C.NAME = N'USED_AMOUNT'", "DROP CONSTRAINT ", "QUOTENAME(@DEFAULT_NAME)",
			"\nGO\n", "ALTER TABLE AI_QUOTA ALTER COLUMN USED_AMOUNT DECIMAL(18,6) NULL;\nGO\n",
			"DEFAULT 0 FOR USED_AMOUNT;\nGO\n");
		assertThat(sql).contains("ALTER TABLE AI_QUOTA ALTER COLUMN AMOUNT_LIMIT DECIMAL(18,6) NULL;\nGO\n",
			"ALTER TABLE AI_BILL ALTER COLUMN AMOUNT DECIMAL(18,6) NULL;\nGO\n",
			"WHERE REQUEST_ID IS NOT NULL;\nGO\n", "GENERATION_VERSION BIGINT NOT NULL DEFAULT 1;\nGO\n");
	}

	private static String reconciliation(String directory) throws Exception {
		String sql = migration(directory).getContentAsString(StandardCharsets.UTF_8).replace("\r", "");
		int start = sql.indexOf("UPDATE ai_quota\n");
		return sql.substring(start, sql.indexOf(';', start));
	}

	/** 各库原生日期函数单独核对，余额和过滤逻辑必须与实测的 PG 版本逐字一致。 */
	@ParameterizedTest
	@ValueSource(strings = {"migration", "migration-mysql", "migration-dm", "migration-og",
		"migration-oracle", "migration-sqlserver"})
	void reconcileEmptyAndPopulatedQuotas(String directory, @TempDir Path temp) throws Exception {
		String update = reconciliation(directory);
		List<String> dates = switch (directory) {
			case "migration-oracle", "migration-dm" -> List.of("TRUNC(SYSDATE, 'DD')", "TRUNC(SYSDATE, 'IW')",
				"TRUNC(SYSDATE, 'MM')", "TRUNC(SYSDATE, 'YYYY')");
			case "migration-mysql" -> List.of("CURRENT_DATE", "DATE_SUB(CURRENT_DATE, INTERVAL WEEKDAY(CURRENT_DATE) DAY)",
				"DATE_SUB(CURRENT_DATE, INTERVAL (DAYOFMONTH(CURRENT_DATE) - 1) DAY)", "MAKEDATE(YEAR(CURRENT_DATE), 1)");
			case "migration-sqlserver" -> List.of("DATETRUNC(day, CURRENT_TIMESTAMP)", "DATETRUNC(iso_week, CURRENT_TIMESTAMP)",
				"DATETRUNC(month, CURRENT_TIMESTAMP)", "DATETRUNC(year, CURRENT_TIMESTAMP)");
			default -> List.of("DATE_TRUNC('day', CURRENT_TIMESTAMP)", "DATE_TRUNC('week', CURRENT_TIMESTAMP)",
				"DATE_TRUNC('month', CURRENT_TIMESTAMP)", "DATE_TRUNC('year', CURRENT_TIMESTAMP)");
		};
		var periods = List.of("day", "week", "month", "year");
		for (int i = 0; i < periods.size(); i++) {
			String prefix = "WHEN '" + periods.get(i) + "' THEN ";
			assertThat(update).containsOnlyOnce(prefix + dates.get(i));
			update = update.replace(prefix + dates.get(i), prefix + "DATE_TRUNC('" + periods.get(i) + "', CURRENT_TIMESTAMP)");
		}
		assertThat(update).isEqualTo(reconciliation("migration"));
		try (var source = new SingleConnectionDataSource("jdbc:h2:mem:;MODE=PostgreSQL", true)) {
			var jdbc = new JdbcTemplate(source);
			H2Flyway.migrations(source, temp, "21").migrate();
			assertThat(jdbc.update(update)).isZero();
			jdbc.update("""
				insert into ai_quota(id,tenant_id,period,used_amount,status,is_deleted,reset_time,create_time) values
				(1,'s1','day',2,1,0,null,null),(2,'s1','week',2,1,0,null,null),
				(3,'s1','month',2,1,0,null,null),(4,'s1','year',2,1,0,null,null),
				(5,'v1','day',2,0,0,null,null),(6,'v1','week',2,1,1,null,null),
				(7,'v1','month',2,1,0,dateadd('day',-1,current_timestamp),null),
				(8,'v1','year',2,1,0,null,dateadd('day',1,current_timestamp))
				""");
			jdbc.update(update);
			assertThat(jdbc.queryForObject("select sum(used_amount) from ai_quota", BigDecimal.class)).isEqualByComparingTo("16");
			jdbc.update("""
				insert into ai_bill(id,tenant_id,amount,call_time,is_deleted) values
				(1,'s1',0.000001,current_timestamp,0),(2,'s1',0.001,current_timestamp,0),
				(3,'s1',3,current_timestamp,1),(4,'s1',7,dateadd('year',-2,current_timestamp),0),
				(5,'s1',4,dateadd('day',1,current_timestamp),0),(6,'v1',5,current_timestamp,0)
				""");
			jdbc.update(update);
			jdbc.update(update);
			assertThat(jdbc.queryForList("select used_amount from ai_quota where id<5", BigDecimal.class))
				.containsOnly(new BigDecimal("0.001001"));
			assertThat(jdbc.queryForList("select used_amount from ai_quota where id>=5", BigDecimal.class))
				.containsOnly(new BigDecimal("2.000000"));
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"migration", "migration-mysql", "migration-dm", "migration-og",
		"migration-oracle", "migration-sqlserver"})
	void dialectSpecificDdl(String directory) throws Exception {
		String sql = migration(directory).getContentAsString(StandardCharsets.UTF_8)
			.toUpperCase(Locale.ROOT).replaceAll("[ \\t]+", " ").replace("\r", "");
		assertThat(sql).containsOnlyOnce("ADD CONFIG_VERSION").containsOnlyOnce("CREATE TABLE SYS_SERIAL_NUMBER_SEGMENT")
			.contains("PRIMARY KEY (SERIAL_CODE, PERIOD_KEY)").doesNotContain("ADD COLUMN IF NOT EXISTS");
		String money = switch (directory) {
			case "migration-oracle" -> "NUMBER(18,6)";
			case "migration", "migration-og" -> "NUMERIC(18,6)";
			default -> "DECIMAL(18,6)";
		};
		assertThat(sql).contains("AMOUNT_LIMIT ", "USED_AMOUNT ", "ALTER TABLE AI_BILL", "FROM AI_BILL",
			"GENERATION_VERSION ", "OWNER_REQUEST_ID ", "CREATE TABLE AI_QUOTA_RESERVATION",
			"UNIQUE (TENANT_ID, REQUEST_ID)", "ESTIMATED_AMOUNT " + money, "ACTUAL_AMOUNT " + money);
		for (String name : List.of("AMOUNT_LIMIT", "USED_AMOUNT", "AMOUNT")) {
			assertThat(sql).containsPattern("\\b" + name + " (?:TYPE )?" + Pattern.quote(money));
		}
		if (directory.equals("migration-oracle")) {
			assertThat(sql).contains("ALTER TABLE AI_QUOTA MODIFY AMOUNT_LIMIT NUMBER(18,6);",
				"ALTER TABLE AI_QUOTA MODIFY USED_AMOUNT NUMBER(18,6);", "ALTER TABLE AI_BILL MODIFY AMOUNT NUMBER(18,6);",
				"ALTER TABLE AI_MESSAGE MODIFY AMOUNT NUMBER(18,6);", "GENERATION_VERSION NUMBER(19) DEFAULT 1 NOT NULL",
				"OWNER_REQUEST_ID VARCHAR2(64)", "CANCEL_REQUESTED NUMBER(1) DEFAULT 0 NOT NULL");
			assertThat(sql).contains("SESSION_EPOCH NUMBER(19) DEFAULT 1 NOT NULL",
				"CONFIG_VERSION NUMBER(19) DEFAULT 1 NOT NULL", "SERIAL_CODE VARCHAR2(64)",
				"MAX_ID NUMBER(19)", "UPDATE_TIME TIMESTAMP")
				.doesNotContain("ADD COLUMN", "NOT NULL DEFAULT", "DEFAULT '' NOT NULL", " BIGINT");
		} else if (directory.equals("migration-sqlserver")) {
			assertThat(sql).contains("LEASE_UNTIL DATETIME2;\nGO\n", "CONFIG_VERSION BIGINT NOT NULL DEFAULT 1;\nGO\n",
				"SERIAL_CODE NVARCHAR(64)", "MAX_ID BIGINT", "UPDATE_TIME DATETIME2")
				.doesNotContain("ADD COLUMN", " TIMESTAMP").endsWith(");\nGO\n");
		} else {
			assertThat(sql).contains("CONFIG_VERSION BIGINT DEFAULT 1 NOT NULL", "MAX_ID BIGINT",
				directory.equals("migration-mysql") ? "UPDATE_TIME DATETIME(6)" : "UPDATE_TIME TIMESTAMP");
		}
	}
}
