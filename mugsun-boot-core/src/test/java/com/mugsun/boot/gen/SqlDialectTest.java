package com.mugsun.boot.gen;

import com.mybatisflex.core.dialect.DbType;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 方言族归并与 §5 运行时 SQL 片段（不启容器）：保证 PG 路径保留 ON CONFLICT/now()，
 * Oracle/达梦路径出 MERGE/SYSTIMESTAMP/ALTER SESSION 等。
 */
class SqlDialectTest {

	@Test
	void ofMapsDamengAndOracleToOracleFamily() {
		assertThat(SqlDialect.of(DbType.DM)).isEqualTo(SqlDialect.ORACLE);
		assertThat(SqlDialect.of(DbType.ORACLE)).isEqualTo(SqlDialect.ORACLE);
		assertThat(SqlDialect.of(DbType.ORACLE_12C)).isEqualTo(SqlDialect.ORACLE);
		assertThat(SqlDialect.of(DbType.OCEAN_BASE_ORACLE)).isEqualTo(SqlDialect.ORACLE);
	}

	@Test
	void ofMapsPgFamilyAndKingbaseToPostgres() {
		assertThat(SqlDialect.of(DbType.POSTGRE_SQL)).isEqualTo(SqlDialect.POSTGRES);
		assertThat(SqlDialect.of(DbType.KINGBASE_ES)).isEqualTo(SqlDialect.POSTGRES);
		assertThat(SqlDialect.of(DbType.OPENGAUSS)).isEqualTo(SqlDialect.POSTGRES);
		assertThat(SqlDialect.of(null)).isEqualTo(SqlDialect.POSTGRES);
	}

	@Test
	void currentTimestampBranches() {
		assertThat(SqlDialect.POSTGRES.currentTimestamp()).isEqualTo("now()");
		assertThat(SqlDialect.MYSQL.currentTimestamp()).isEqualTo("now()");
		assertThat(SqlDialect.ORACLE.currentTimestamp()).isEqualTo("SYSTIMESTAMP");
	}

	@Test
	void dropTableAndDefaultOrder() {
		assertThat(SqlDialect.POSTGRES.dropTable("t")).isEqualTo("DROP TABLE IF EXISTS t");
		assertThat(SqlDialect.ORACLE.dropTable("t")).isEqualTo("DROP TABLE t");
		assertThat(SqlDialect.POSTGRES.notNullDefaultZero()).isEqualTo(" NOT NULL DEFAULT 0");
		assertThat(SqlDialect.ORACLE.notNullDefaultZero()).isEqualTo(" DEFAULT 0 NOT NULL");
	}

	@Test
	void ofMapsMysqlFamily() {
		assertThat(SqlDialect.of(DbType.MYSQL)).isEqualTo(SqlDialect.MYSQL);
		assertThat(SqlDialect.of(DbType.MARIADB)).isEqualTo(SqlDialect.MYSQL);
		assertThat(SqlDialect.MYSQL.mysqlFamily()).isTrue();
		assertThat(SqlDialect.MYSQL.postgresFamily()).isFalse();
		assertThat(SqlDialect.MYSQL.oracleFamily()).isFalse();
	}

	@Test
	void schemaInitAndExistsSql() {
		assertThat(SqlDialect.POSTGRES.schemaInitSql("tenant_a")).isEqualTo("SET search_path TO tenant_a");
		assertThat(SqlDialect.MYSQL.schemaInitSql("tenant_a")).isEqualTo("USE `tenant_a`");
		assertThat(SqlDialect.ORACLE.schemaInitSql("TENANT_A"))
			.isEqualTo("ALTER SESSION SET CURRENT_SCHEMA = TENANT_A");
		assertThat(SqlDialect.POSTGRES.schemaExistsSql()).contains("information_schema.schemata");
		assertThat(SqlDialect.MYSQL.schemaExistsSql()).contains("information_schema.schemata");
		assertThat(SqlDialect.ORACLE.schemaExistsSql()).contains("ALL_USERS");
	}

	@Test
	void upsertTableColumnPgKeepsOnConflict() {
		String sql = RuntimeSql.upsertTableColumn(SqlDialect.POSTGRES);
		assertThat(sql).contains("on conflict").contains("now()").doesNotContain("MERGE");
	}

	@Test
	void upsertTableColumnOracleUsesMergeAndSystimestamp() {
		String sql = RuntimeSql.upsertTableColumn(SqlDialect.ORACLE);
		assertThat(sql).containsIgnoringCase("MERGE INTO").contains("SYSTIMESTAMP")
			.doesNotContain("on conflict").doesNotContain("now()");
	}

	@Test
	void upsertWorkbenchAndSerialAndFlow() {
		assertThat(RuntimeSql.upsertWorkbenchShortcut(SqlDialect.ORACLE)).containsIgnoringCase("MERGE INTO");
		assertThat(RuntimeSql.upsertSerialRecord(SqlDialect.ORACLE)).contains("GREATEST")
			.contains("SYSTIMESTAMP");
		assertThat(RuntimeSql.upsertSerialRecord(SqlDialect.POSTGRES)).contains("on conflict")
			.contains("greatest");
		assertThat(RuntimeSql.insertFlowUser(SqlDialect.ORACLE)).contains("SYSTIMESTAMP");
		assertThat(RuntimeSql.insertFlowUser(SqlDialect.POSTGRES)).contains("now()");
	}

	@Test
	void noticeReadPgUsesXmaxOracleUsesAppLevelSql() {
		assertThat(RuntimeSql.upsertNoticeReadPg()).contains("xmax").contains("on conflict");
		assertThat(RuntimeSql.insertNoticeRead(SqlDialect.ORACLE)).contains("SYSTIMESTAMP")
			.doesNotContain("on conflict");
		assertThat(RuntimeSql.bumpNoticeRead(SqlDialect.ORACLE)).startsWith("update sys_notice_read");
	}

	@Test
	void upsertTableColumnMysqlUsesOnDuplicateKeyUpdate() {
		String sql = RuntimeSql.upsertTableColumn(SqlDialect.MYSQL);
		assertThat(sql).containsIgnoringCase("on duplicate key update").contains("now()")
			.doesNotContain("on conflict").doesNotContain("MERGE");
		assertThat(RuntimeSql.upsertWorkbenchShortcut(SqlDialect.MYSQL))
			.containsIgnoringCase("on duplicate key update").doesNotContain("on conflict");
		assertThat(RuntimeSql.upsertSerialRecord(SqlDialect.MYSQL))
			.containsIgnoringCase("on duplicate key update").contains("greatest")
			.doesNotContain("on conflict");
	}

	@Test
	void ofUrlDetectsDmPostgresAndMysql() {
		assertThat(DbDialects.ofUrl("jdbc:dm://127.0.0.1:5236")).isEqualTo(SqlDialect.ORACLE);
		assertThat(DbDialects.ofUrl("jdbc:postgresql://127.0.0.1:5432/mugsun")).isEqualTo(SqlDialect.POSTGRES);
		assertThat(DbDialects.ofUrl("jdbc:mysql://127.0.0.1:3306/mugsun")).isEqualTo(SqlDialect.MYSQL);
		assertThat(DbDialects.ofUrl(null)).isEqualTo(SqlDialect.POSTGRES);
	}

	@Test
	void limitOneBranches() {
		assertThat(SqlDialect.POSTGRES.limitOne()).isEqualTo(" LIMIT 1");
		assertThat(SqlDialect.MYSQL.limitOne()).isEqualTo(" LIMIT 1");
		assertThat(SqlDialect.ORACLE.limitOne()).isEqualTo(" FETCH FIRST 1 ROWS ONLY");
	}

	@Test
	void castVarcharUsesLengthForAllFamilies() {
		assertThat(SqlDialect.ORACLE.castVarchar("su.id")).isEqualTo("CAST(su.id AS VARCHAR(64))");
		assertThat(SqlDialect.POSTGRES.castVarchar("id")).isEqualTo("CAST(id AS VARCHAR(64))");
		assertThat(SqlDialect.MYSQL.castVarchar("id")).isEqualTo("CAST(id AS CHAR(64))");
		assertThat(SqlDialect.SQLSERVER.castVarchar("id")).isEqualTo("CAST(id AS NVARCHAR(64))");
	}

	@Test
	void formatDateCoversAllSixDatabaseDialects() {
		assertThat(SqlDialect.of(DbType.POSTGRE_SQL).formatDate("login_time"))
			.isEqualTo("TO_CHAR(login_time, 'YYYY-MM-DD')");
		assertThat(SqlDialect.of(DbType.OPENGAUSS).formatDate("login_time"))
			.isEqualTo("TO_CHAR(login_time, 'YYYY-MM-DD')");
		assertThat(SqlDialect.of(DbType.KINGBASE_ES).formatDate("login_time"))
			.isEqualTo("TO_CHAR(login_time, 'YYYY-MM-DD')");
		assertThat(SqlDialect.of(DbType.ORACLE).formatDate("create_time"))
			.isEqualTo("TO_CHAR(create_time, 'YYYY-MM-DD')");
		assertThat(SqlDialect.of(DbType.ORACLE_12C).formatDate("create_time"))
			.isEqualTo("TO_CHAR(create_time, 'YYYY-MM-DD')");
		assertThat(SqlDialect.of(DbType.DM).formatDate("create_time"))
			.isEqualTo("TO_CHAR(create_time, 'YYYY-MM-DD')");
		assertThat(SqlDialect.of(DbType.MYSQL).formatDate("login_time"))
			.isEqualTo("DATE_FORMAT(login_time, '%Y-%m-%d')");
		assertThat(SqlDialect.of(DbType.MARIADB).formatDate("create_time"))
			.isEqualTo("DATE_FORMAT(create_time, '%Y-%m-%d')");
		assertThat(SqlDialect.of(DbType.SQLSERVER).formatDate("login_time"))
			.isEqualTo("CONVERT(VARCHAR(10), login_time, 23)");
		assertThat(SqlDialect.of(DbType.SQLSERVER_2005).formatDate("create_time"))
			.isEqualTo("CONVERT(VARCHAR(10), create_time, 23)");
	}

	@Test
	void sqlServerFamilyDialectAndRuntimeSql() {
		assertThat(SqlDialect.of(DbType.SQLSERVER)).isEqualTo(SqlDialect.SQLSERVER);
		assertThat(SqlDialect.of(DbType.SQLSERVER_2005)).isEqualTo(SqlDialect.SQLSERVER);
		assertThat(SqlDialect.SQLSERVER.sqlServerFamily()).isTrue();
		assertThat(SqlDialect.SQLSERVER.currentTimestamp()).isEqualTo("SYSDATETIME()");
		assertThat(SqlDialect.SQLSERVER.dropTable("t")).isEqualTo("DROP TABLE IF EXISTS t");
		assertThat(SqlDialect.SQLSERVER.notNullDefaultZero()).isEqualTo(" NOT NULL DEFAULT 0");
		assertThat(SqlDialect.SQLSERVER.schemaInitSql("tenant_a")).isEqualTo("USE [tenant_a]");
		assertThat(SqlDialect.SQLSERVER.schemaExistsSql()).contains("sys.schemas");
		assertThat(SqlDialect.SQLSERVER.limitOne()).isEqualTo(" OFFSET 0 ROWS FETCH NEXT 1 ROWS ONLY");
		assertThat(SqlDialect.SQLSERVER.columnType("String", true)).isEqualTo("NVARCHAR(MAX)");
		assertThat(SqlDialect.SQLSERVER.columnType("LocalDateTime", false)).isEqualTo("DATETIME2");

		assertThat(DbDialects.ofUrl("jdbc:sqlserver://127.0.0.1:1433;databaseName=mugsun")).isEqualTo(SqlDialect.SQLSERVER);
		assertThat(DbDialects.ofUrl("jdbc:oracle:thin:@//127.0.0.1:1521/FREEPDB1")).isEqualTo(SqlDialect.ORACLE);

		assertThat(RuntimeSql.upsertTableColumn(SqlDialect.SQLSERVER))
			.contains("MERGE INTO").contains("SYSDATETIME()").endsWith(";");
		assertThat(RuntimeSql.upsertWorkbenchShortcut(SqlDialect.SQLSERVER))
			.contains("MERGE INTO").contains("SYSDATETIME()").endsWith(";");
		assertThat(RuntimeSql.upsertSerialRecord(SqlDialect.SQLSERVER))
			.contains("MERGE INTO").contains("CASE WHEN t.last_number >= s.last_number").endsWith(";");
		assertThat(RuntimeSql.insertFlowUser(SqlDialect.SQLSERVER)).contains("SYSDATETIME()");
	}
	@org.junit.jupiter.params.ParameterizedTest
	@org.junit.jupiter.params.provider.EnumSource(SqlDialect.class)
	void workflowQueriesUseDialectAndOneTenantParameter(SqlDialect dialect) {
		String lock = RuntimeSql.lockRow(dialect, "flow_task", "id = ?");
		if (dialect == SqlDialect.SQLSERVER) {
			assertThat(lock).contains("WITH (UPDLOCK, ROWLOCK)").doesNotContain("FOR UPDATE");
			assertThat(dialect.charLength("node_code")).isEqualTo("LEN(node_code)");
		} else {
			assertThat(lock).endsWith("FOR UPDATE");
			assertThat(dialect.charLength("node_code")).isEqualTo("LENGTH(node_code)");
		}
		assertThat(RuntimeSql.flowCreatorInTenant(dialect)).contains("exists", "creator.tenant_id = ?",
			"creator.is_deleted = 0", dialect.castVarchar("creator.id") + " = i.create_by")
			.containsOnlyOnce("?").doesNotContain(" in (");
	}
}
