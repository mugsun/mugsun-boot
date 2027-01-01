package com.mugsun.boot.db;

import com.mugsun.boot.db.SqlAstMigrationHelper.Field;
import com.mugsun.boot.db.SqlAstMigrationHelper.IndexAst;
import com.mugsun.boot.db.SqlAstMigrationHelper.Migration;
import com.mugsun.boot.db.SqlAstMigrationHelper.Script;
import net.sf.jsqlparser.expression.CaseExpression;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.NullValue;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.alter.AlterOperation;
import net.sf.jsqlparser.statement.create.table.ColumnDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static com.mugsun.boot.db.SqlAstMigrationHelper.id;
import static com.mugsun.boot.db.SqlAstMigrationHelper.parse;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SqlAstMigrationGuardTest {
	// 外部服务凭证允许留空（匿名或不启用），仍要求密文宽度。其余凭证必须非空。
	private static final Set<String> OPTIONAL = Set.of("sys_oss.secret_key", "sys_sms.secret_key",
		"sys_notify_channel.secret", "gis_map_provider.secret", "ai_model.secret_key",
		"ai_vector_store.password", "ai_datasource.password");

	@Test
	void parsesAllEightBaselinesIncludingDynamicDdl() {
		var baselines = SqlAstMigrationHelper.migrations().stream()
			.filter(m -> m.script().source().endsWith("__baseline.sql")).toList();
		assertThat(baselines).hasSize(8);
		for (Migration migration : baselines) {
			var script = migration.script();
			// 统计包含 EXECUTE、条件分支、分区和同名重建，防止包裹语句被当成整块注释丢弃。
			int[] minimum = switch ((migration.track() ? "track/" : "") + migration.dialect()) {
				case "migration" -> new int[]{111, 75, 103, 37};
				case "migration-og" -> new int[]{109, 73, 106, 43};
				case "migration-dm" -> new int[]{109, 72, 106, 42};
				case "migration-oracle", "migration-mysql", "migration-sqlserver" -> new int[]{109, 72, 99, 37};
				case "track/migration" -> new int[]{21, 14, 35, 15};
				case "track/migration-mysql" -> new int[]{17, 0, 50, 15};
				default -> throw new AssertionError(script.source());
			};
			assertThat(script.tables()).as(script.source()).hasSizeGreaterThanOrEqualTo(minimum[0]);
			assertThat(script.alters()).as(script.source()).hasSizeGreaterThanOrEqualTo(minimum[1]);
			assertThat(script.indexes()).as(script.source()).hasSizeGreaterThanOrEqualTo(minimum[2]);
			assertThat(script.indexes().stream().filter(IndexAst::unique).count()).as(script.source())
				.isGreaterThanOrEqualTo(minimum[3]);
		}
	}

	@Test
	void credentialsAndOracleDefaultsMatchReleasedSchemaContracts() {
		Map<String, Map<String, Credential>> schemas = new HashMap<>();
		for (Migration migration : SqlAstMigrationHelper.migrations()) {
			var script = migration.script();
			String schema = (migration.track() ? "track/" : "main/") + migration.dialect();
			Map<String, Credential> state = schemas.computeIfAbsent(schema, ignored -> new HashMap<>());
			List<String> findings = unsafeCredentials(script, state, migration.dialect());
			// 已发布且受摘要保护的 MySQL V1 扩宽时漏写 NOT NULL。锁定这一处真实缺陷，
			// 保留可空状态，后续迁移及其他列不豁免。
			if (!migration.track() && migration.dialect().equals("migration-mysql")
				&& script.source().endsWith(MigrationBaseline.MAIN)) {
				String key = "sys_tenant_datasource.ds_password";
				assertThat(findings).as(script.source()).containsExactly(key);
				assertThat(state).containsEntry(key, new Credential(true, false));
				assertThat(script.fields()).filteredOn(f -> f.key().equals(key) && f.operation() != null)
					.singleElement().satisfies(f -> {
						assertThat(f.operation()).isEqualTo(AlterOperation.MODIFY);
						assertThat(f.nullability()).isEqualTo(SqlAstMigrationHelper.Nullability.UNCHANGED);
					});
			}
			else {
				assertThat(findings).as(script.source()).isEmpty();
			}
			if (!migration.track() && script.source().endsWith(MigrationBaseline.MAIN)) {
				assertThat(script.fields()).filteredOn(f -> !f.required()).extracting(Field::key).containsAll(OPTIONAL);
			}
			if (migration.dialect().equals("migration-oracle")) {
				assertThat(badOracleDefaults(script)).as(script.source()).isEmpty();
			}
		}
	}

	private record Credential(boolean wide, boolean required) {}

	private static List<String> unsafeCredentials(Script script) {
		return unsafeCredentials(script, new HashMap<>());
	}

	private static List<String> unsafeCredentials(Script script, Map<String, Credential> state) {
		return unsafeCredentials(script, state, "migration");
	}

	private static List<String> unsafeCredentials(Script script, Map<String, Credential> state, String dialect) {
		Set<String> bad = new LinkedHashSet<>();
		String legacy = "sys_tenant_datasource.ds_password";
		for (Field field : script.fields()) {
			String key = field.key();
			if (!field.name().matches("(?:\\w+_)?(?:password|secret|secret_key|cipher|ciphertext)")
				|| key.equals("sys_user.must_change_password")) {
				continue;
			}
			boolean definition = field.operation() == null || field.operation() == AlterOperation.ADD;
			// 独立检查增量脚本时，假设已有列符合契约。建表及新增列必须自行声明宽度和非空性。
			Credential prior = state.getOrDefault(key, new Credential(true, true));
			boolean wide = field.declaresType() ? field.wideEnough() : !definition && prior.wide();
			// MySQL MODIFY / CHANGE 重写整列定义，省略 NOT NULL 会恢复为可空。
			boolean redefinesColumn = dialect.equals("migration-mysql")
				&& (field.operation() == AlterOperation.MODIFY || field.operation() == AlterOperation.CHANGE);
			boolean required = switch (field.nullability()) {
				case REQUIRED -> true;
				case NULLABLE -> false;
				case UNCHANGED -> !definition && !redefinesColumn && prior.required();
			};
			state.put(key, new Credential(wide, required));
			// 仅允许旧数据源口令列在建表时暂窄，非空检查始终执行。脚本结束时必须已扩宽。
			boolean pendingWiden = key.equals(legacy) && field.operation() == null;
			if ((!wide && !pendingWiden) || (!required && !OPTIONAL.contains(key))) {
				bad.add(key);
			}
		}
		if (state.containsKey(legacy) && !state.get(legacy).wide()) {
			bad.add(legacy);
		}
		return List.copyOf(bad);
	}

	private static List<String> badOracleDefaults(Script script) {
		return script.fields().stream().filter(f -> f.required() && f.emptyDefault()).map(Field::key).toList();
	}

	// DM/OG 的早期基线包含全量唯一键，部分在后续段被 DROP 后按 CASE 重建。
	// 锁定表、索引、全部键和出现次数，既不豁免整张表，也不让新建同名索引绕过检查。
	private static final String HISTORICAL = """
		sys_user.uk_user_tenant_username(tenant_id,username)
		sys_serial_number.uk_serial_code(code)
		sys_serial_number_record.uk_serial_record(serial_code,record_date)
		sys_table_column.uk_table_column_user(user_id,table_key)
		help_page_binding.uk_help_binding(route_path,doc_id)
		sys_message_user.uk_message_user(message_id,user_id)
		sys_message_template.uk_message_template_code(code)
		gen_config.uk_gen_config_table(table_name)
		sys_notice_scope.uk_notice_scope(notice_id,scope_type,scope_id)
		sys_notice_read.uk_notice_read(notice_id,user_id)
		sys_workbench_shortcut.uk_workbench_shortcut_user(user_id)
		sys_user_oauth.uk_user_oauth_source_openid(source,open_id)
		sys_oauth_client.uk_oauth_client_id(client_id)
		sys_tenant_datasource.uk_tenant_ds_code(tenant_code)
		sys_form.uk_form_key(form_key)
		sys_client.uk_sys_client_id(client_id)
		gen_table.uk_gen_table_name(table_name)
		sys_notify_template.uk_notify_template_code(code)
		sys_notify_channel.uk_notify_channel(channel)
		sys_tenant.uk_tenant_code(tenant_code)
		sys_param.uk_param_key(param_key)
		sys_dict.uk_dict_code_key(code,dict_key)
		sys_user_role.uk_user_role(user_id,role_id)
		sys_role_menu.uk_role_menu(role_id,menu_id)
		sys_role_dept.uk_role_dept(role_id,dept_id)
		gis_map_provider.uk_gis_map_provider(tenant_id,provider)
		ai_kb_vector.uk_ai_kb_vector_seg(segment_id)
		""";

	private static List<String> existingFullKeys(Migration migration) {
		String source = migration.script().source();
		// 同一租户的计费与额度预留都按请求去重，删除后仍保留幂等键。
		if (source.endsWith("V21__phase4_security_ai_hardening.sql")) {
			String bill = Set.of("migration-oracle", "migration-dm").contains(migration.dialect())
				? "ai_bill.uk_ai_bill_request(CASE WHEN request_id IS NOT NULL THEN tenant_id END,request_id)"
				: "ai_bill.uk_ai_bill_request(tenant_id,request_id)";
			return List.of(bill, "ai_quota_reservation.__unique(tenant_id,request_id)");
		}
		// 原始采集事件没有逻辑删除语义。T7 将基线唯一键替换为包含应用标识的键。
		if (source.endsWith("T7__track_application_scoped_identity.sql")) {
			return List.of("track_event.uk_track_event_app_id_received(app_key,event_id,received_at)");
		}
		if (!source.endsWith("__baseline.sql")) {
			return List.of();
		}
		if (migration.track()) {
			// 原始事件去重键、汇总桶及任务游标按业务主键全局去重。
			String eventKey = migration.dialect().equals("migration") ? "__unique" : "uk_track_event_id_received";
			return List.of("track_event." + eventKey + "(event_id,received_at)",
				"track_stats_5m.uk_stats_5m(app_key,dim_type,dim_key,bucket_time)",
				"track_stats_day.uk_stats_day(app_key,dim_type,dim_key,stat_date)",
				"track_stats_vitals.uk_stats_vitals(app_key,stat_date,metric,url_path,bucket)",
				"track_rollup_cursor.uk_rollup_cursor(job_key,app_key)");
		}
		// 初建流水号键、审计防分叉键及 tenant-code-full-unique 段（租户编码不得复用）。
		List<String> full = new ArrayList<>(List.of("sys_serial_number_record.uk_serial_record(serial_code,record_date)",
			"sys_oper_log.uk_oper_log_chain_prev(chain_prev)", "sys_tenant.uk_tenant_code(tenant_code)"));
		// 核心基线先建全局用户名约束，再 DROP 并切换到租户内唯一。PG/OG 使用列内 UNIQUE。
		String usernameKey = Set.of("migration", "migration-og").contains(migration.dialect())
			? "__inline_unique" : "sys_user_username_key";
		full.add("sys_user." + usernameKey + "(username)");
		if (Set.of("migration-dm", "migration-og").contains(migration.dialect())) {
			HISTORICAL.lines().forEach(full::add);
		}
		if (migration.dialect().equals("migration-dm")) {
			full.add("sys_rate_limit.idx_sys_rate_limit_code(rule_code)");
			full.add("sys_holiday.idx_sys_holiday_date(holiday_date)");
		}
		return full;
	}

	@Test
	void uniqueKeysExcludeDeletedRowsExceptDocumentedFullKeys() {
		for (Migration migration : SqlAstMigrationHelper.migrations()) {
			assertThat(fullKeys(migration.script())).as(migration.script().source())
				.containsExactlyInAnyOrderElementsOf(existingFullKeys(migration));
		}
	}

	private static List<String> fullKeys(Script script) {
		return script.indexes().stream().filter(IndexAst::unique)
			.filter(index -> !protectedKey(index)).map(SqlAstMigrationGuardTest::signature).toList();
	}

	private static String signature(IndexAst index) {
		return index.table() + "." + index.name() + index.keys().stream()
			.map(key -> key instanceof Column column ? id(column.getColumnName()) : key.toString())
			.collect(Collectors.joining(",", "(", ")"));
	}

	private static boolean protectedKey(IndexAst index) {
		return live(index.filter()) || index.keys().stream().allMatch(key -> {
			if (!(unwrap(key) instanceof CaseExpression expr) || expr.getSwitchExpression() != null
				|| expr.getWhenClauses().size() != 1
				|| (expr.getElseExpression() != null && !(expr.getElseExpression() instanceof NullValue))) {
				return false;
			}
			var when = expr.getWhenClauses().getFirst();
			return live(when.getWhenExpression()) && !(when.getThenExpression() instanceof NullValue);
		});
	}

	private static Expression unwrap(Expression expression) {
		while (expression instanceof ParenthesedExpressionList<?> list && list.size() == 1) {
			expression = list.getFirst();
		}
		return expression;
	}

	// AND 中任一必要条件即可，OR、字面量及其他列上的比较均不能证明未删除。
	private static boolean live(Expression expression) {
		Expression node = unwrap(expression);
		if (node instanceof AndExpression and) {
			return live(and.getLeftExpression()) || live(and.getRightExpression());
		}
		if (!(node instanceof EqualsTo equal)) {
			return false;
		}
		Expression left = unwrap(equal.getLeftExpression());
		Expression right = unwrap(equal.getRightExpression());
		return deletedEqualsZero(left, right) || deletedEqualsZero(right, left);
	}

	private static boolean deletedEqualsZero(Expression flag, Expression value) {
		return flag instanceof Column column && id(column.getColumnName()).equals("is_deleted")
			&& value instanceof LongValue number && number.getValue() == 0;
	}

	@Test
	void honorsOracleCharAndByteLengthUnits() {
		var script = parse("s1", """
			CREATE TABLE t (k1 VARCHAR2(255 CHAR), k2 VARCHAR2(64 CHAR), k3 VARCHAR2(255 BYTE));
			""");
		assertThat(script.fields()).extracting(Field::wideEnough).containsExactly(true, false, true);
	}

	@Test
	void rejectsShortSecretAndBothEmptyDefaultsInCommentedDdl() {
		var script = parse("s1", """
			-- comment
			CREATE TABLE bad_sec (
			  secret_key VARCHAR2(64) NOT NULL DEFAULT (''),
			  token_val VARCHAR2(64) NOT NULL DEFAULT ( '' )
			);
			""");
		assertThat(unsafeCredentials(script)).containsExactly("bad_sec.secret_key");
		assertThat(badOracleDefaults(script)).containsExactly("bad_sec.secret_key", "bad_sec.token_val");
	}

	@Test
	void detectsNestedAndNationalCharacterEmptyDefaults() {
		var script = parse("s1", """
			CREATE TABLE t (k1 VARCHAR2(8) DEFAULT ( ( '' ) ) NOT NULL,
				k2 VARCHAR2(8) NOT NULL DEFAULT (N''), k3 VARCHAR2(8) DEFAULT ( ' ' ) NOT NULL);
			""");
		assertThat(badOracleDefaults(script)).containsExactly("t.k1", "t.k2");
	}

	@Test
	void requiresBalancedParenthesesAcrossSeparateSpecTokens() {
		ColumnDefinition column = new ColumnDefinition();
		column.setColumnSpecs(List.of("DEFAULT", "(", "(", "N''", ")", ")", "NOT", "NULL"));
		assertThat(new Field("t", column, null).emptyDefault()).isTrue();
		column.setColumnSpecs(List.of("DEFAULT", "(", "(", "''", ")", "NOT", "NULL"));
		assertThat(new Field("t", column, null).emptyDefault()).isFalse();
	}

	@Test
	void acceptsReversedEqualityForBothFormsOfUniqueIndex() {
		var script = parse("s1", """
			CREATE UNIQUE INDEX i1 ON t (k1) WHERE 0 = is_deleted;
			CREATE UNIQUE INDEX i2 ON t (CASE WHEN (0) = is_deleted AND k1 IS NOT NULL THEN k1 END);
			""");
		assertThat(script.indexes()).hasSize(2).allMatch(SqlAstMigrationGuardTest::protectedKey);
	}

	@Test
	void unloggedTablesAndNonclusteredIndexesReachTheSameGuards() {
		var script = parse("s1", """
			CREATE UNLOGGED TABLE t (secret_key VARCHAR(64) NOT NULL, "size" INT);
			CREATE UNIQUE NONCLUSTERED INDEX uk1 ON t (secret_key);
			""");
		assertThat(unsafeCredentials(script)).containsExactly("t.secret_key");
		List<String> violations = new ArrayList<>();
		assertThat(SqlReservedWordGuardTest.scan(script, violations)).isOne();
		assertThat(violations).singleElement().asString().contains("t.size");
		assertThat(fullKeys(script)).containsExactly("t.uk1(secret_key)");
	}

	@Test
	void handlesTemporaryTablesAndPreservesIndexModifiers() {
		var script = parse("s1", """
			CREATE TEMP TABLE t1 (id INT);
			CREATE TEMPORARY TABLE t2 (id INT);
			CREATE OR REPLACE GLOBAL TEMPORARY TABLE t3 (id INT);
			CREATE LOCAL TEMP TABLE t4 (id INT);
			CREATE UNIQUE CLUSTERED INDEX i1 ON t1 (id) WHERE is_deleted = 0;
			CREATE UNIQUE INDEX CONCURRENTLY i2 ON t2 (id) WHERE 0 = is_deleted;
			CREATE BITMAP INDEX i3 ON t3 (id);
			CREATE CONCURRENTLY INDEX i4 ON t4 (id);
			""");
		assertThat(script.tables()).hasSize(4);
		assertThat(script.indexes()).extracting(IndexAst::unique).containsExactly(true, true, false, false);
		assertThat(fullKeys(script)).isEmpty();
	}

	@ParameterizedTest
	@ValueSource(strings = {"CREATE UNLOGGED TABLE t (", "CREATE UNIQUE NONCLUSTERED INDEX i1 ON t (",
		"CREATE UNKNOWN TABLE t (id INT)", "CREATE UNIQUE UNKNOWN INDEX i1 ON t (id)"})
	void refusesUnclassifiedOrBrokenDdlVariants(String sql) {
		assertThatThrownBy(() -> parse("s1", sql)).isInstanceOf(AssertionError.class)
			.hasMessageContaining("s1:1 DDL 解析失败");
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"CREATE TABLE t (id BIGINT, code VARCHAR(32), CONSTRAINT uk_t_code UNIQUE (code))",
		"ALTER TABLE t ADD CONSTRAINT uk_t_code UNIQUE (code)",
		"CREATE TABLE t (code VARCHAR(32) CONSTRAINT uk_t_code UNIQUE)",
		"CREATE TABLE t (code VARCHAR(32), UNIQUE KEY uk_t_code (code))",
		"ALTER TABLE t ADD UNIQUE INDEX uk_t_code (code)"})
	void rejectsNamedUniqueConstraintsWithoutLiveFilter(String sql) {
		assertThat(fullKeys(parse("s1", sql))).containsExactly("t.uk_t_code(code)");
	}

	@Test
	void catchesAnonymousAndInlineUniqueButIgnoresPrimaryKeys() {
		var script = parse("s1", """
			CREATE TABLE t (id BIGINT PRIMARY KEY, k1 INT UNIQUE, k2 INT, UNIQUE(k1, k2));
			ALTER TABLE t ADD UNIQUE (k2);
			ALTER TABLE t ADD k3 INT UNIQUE;
			""");
		assertThat(fullKeys(script)).containsExactlyInAnyOrder("t.__inline_unique(k1)", "t.__unique(k1,k2)",
			"t.__unique(k2)", "t.__inline_unique(k3)");
	}

	@Test
	void permitsOrdinaryKeysAndProtectedAlterIndex() {
		var script = parse("s1", """
			CREATE TABLE t (id INT, k1 INT, PRIMARY KEY (id));
			CREATE INDEX i1 ON t (k1);
			ALTER TABLE t ADD UNIQUE INDEX uk1 ((CASE WHEN is_deleted = 0 THEN k1 END));
			""");
		assertThat(script.indexes()).hasSize(2);
		assertThat(fullKeys(script)).isEmpty();
	}

	@ParameterizedTest
	@ValueSource(strings = {"ALTER TABLE t MODIFY password VARCHAR(255) NULL",
		"ALTER TABLE t ALTER COLUMN password DROP NOT NULL",
		"ALTER TABLE t ALTER COLUMN password NVARCHAR(255) NULL",
		"ALTER TABLE t ALTER COLUMN password TYPE VARCHAR(64)"})
	void rejectsCredentialDowngrades(String sql) {
		assertThat(unsafeCredentials(parse("s1", sql))).containsExactly("t.password");
	}

	@Test
	void wideningCannotMaskExplicitNullOrEarlierDrop() {
		var script = parse("s1", """
			CREATE TABLE sys_tenant_datasource (ds_password VARCHAR(128) NOT NULL);
			ALTER TABLE sys_tenant_datasource MODIFY ds_password VARCHAR(255) NULL;
			CREATE TABLE t (password VARCHAR(255) NOT NULL);
			ALTER TABLE t ALTER COLUMN password DROP NOT NULL;
			ALTER TABLE t ALTER COLUMN password TYPE VARCHAR(512);
			""");
		assertThat(unsafeCredentials(script)).containsExactly("sys_tenant_datasource.ds_password", "t.password");
	}

	@ParameterizedTest
	@ValueSource(strings = {"MODIFY ds_password VARCHAR(255)", "ALTER COLUMN ds_password TYPE VARCHAR(255)"})
	void wideningPreservesPriorNotNull(String action) {
		var script = parse("s1", "CREATE TABLE sys_tenant_datasource (ds_password VARCHAR(128) NOT NULL);"
			+ " ALTER TABLE sys_tenant_datasource " + action);
		assertThat(unsafeCredentials(script)).isEmpty();
	}

	@Test
	void oracleModifyPreservesNotNullUnlessExplicitlyNullable() {
		String ddl = "CREATE TABLE t (password VARCHAR2(255) NOT NULL); ALTER TABLE t MODIFY password VARCHAR2(255)";
		assertThat(unsafeCredentials(parse("s1", ddl + ";"), new HashMap<>(), "migration-oracle")).isEmpty();
		assertThat(unsafeCredentials(parse("s1", ddl + " NULL;"), new HashMap<>(), "migration-oracle"))
			.containsExactly("t.password");
	}

	@ParameterizedTest
	@ValueSource(strings = {"MODIFY password", "CHANGE password password"})
	void mysqlRequiresRestatingNotNull(String action) {
		String ddl = "CREATE TABLE t (password VARCHAR(255) NOT NULL); ALTER TABLE t " + action + " VARCHAR(255)";
		assertThat(unsafeCredentials(parse("s1", ddl + ";"), new HashMap<>(), "migration-mysql"))
			.containsExactly("t.password");
		assertThat(unsafeCredentials(parse("s1", ddl + " NOT NULL;"), new HashMap<>(), "migration-mysql")).isEmpty();
	}

	@Test
	void laterMysqlChangesToTheLegacyColumnStillRequireNotNull() {
		Map<String, Credential> state = new HashMap<>();
		String key = "sys_tenant_datasource.ds_password";
		String sql = "ALTER TABLE sys_tenant_datasource MODIFY COLUMN ds_password VARCHAR(255)";
		assertThat(unsafeCredentials(parse("s1", sql), state, "migration-mysql")).containsExactly(key);
		assertThat(state).containsEntry(key, new Credential(true, false));
		assertThat(unsafeCredentials(parse("s2", sql + " NOT NULL"), state, "migration-mysql")).isEmpty();
		assertThat(state).containsEntry(key, new Credential(true, true));
	}

	@Test
	void keepsWidthAndNullabilityIndependentBetweenScripts() {
		Map<String, Credential> state = new HashMap<>();
		assertThat(unsafeCredentials(parse("s1", "CREATE TABLE t (password VARCHAR(255) NOT NULL)"), state))
			.isEmpty();
		assertThat(unsafeCredentials(parse("s2", "ALTER TABLE t ALTER COLUMN password DROP NOT NULL"), state))
			.containsExactly("t.password");
		assertThat(state.get("t.password")).isEqualTo(new Credential(true, false));
		assertThat(unsafeCredentials(parse("s3", "ALTER TABLE t ALTER COLUMN password TYPE VARCHAR(512)"), state))
			.containsExactly("t.password");
		assertThat(unsafeCredentials(parse("s4", "ALTER TABLE t ALTER COLUMN password SET NOT NULL"), state))
			.isEmpty();
		assertThat(state.get("t.password")).isEqualTo(new Credential(true, true));
	}

	@Test
	void enforcesWidthsAndNullabilityOnCreateAndEveryAlterAction() {
		assertThat(unsafeCredentials(parse("s1", """
			-- CREATE TABLE t (password VARCHAR(512) NOT NULL);
			CREATE TABLE t (password VARCHAR(254) NOT NULL, k1 VARCHAR(32) DEFAULT 'NOT NULL');
			ALTER TABLE t ADD secret_key VARCHAR(255) /* NOT NULL */, ADD cipher NVARCHAR(12) NOT NULL;
			"""))).containsExactly("t.password", "t.secret_key", "t.cipher");
		assertThat(unsafeCredentials(parse("s1", """
			CREATE TABLE t (password VARCHAR(255) CONSTRAINT nn_x NOT NULL);
			ALTER TABLE t ADD client_secret VARCHAR2(512) NOT NULL, ADD cipher NVARCHAR(255) NOT NULL;
			"""))).isEmpty();
	}

	@Test
	void distinguishesEmptyDefaultsFromQuotedTextAndComments() {
		assertThat(badOracleDefaults(parse("s1", """
			CREATE TABLE t (k1 VARCHAR2(8) DEFAULT ('') CONSTRAINT nn_x NOT NULL);
			ALTER TABLE t ADD k2 VARCHAR2(8) NOT NULL /* v1 */ DEFAULT '',
				ADD k3 VARCHAR2(8) DEFAULT (('')) NOT NULL;
			"""))).containsExactly("t.k1", "t.k2", "t.k3");
		assertThat(badOracleDefaults(parse("s1", """
			BEGIN
			EXECUTE IMMEDIATE 'ALTER TABLE t ADD k1 VARCHAR2(8) DEFAULT ''''';
			END;
			/
			CREATE TABLE t2 (k2 VARCHAR2(8) NOT NULL DEFAULT '''', k3 VARCHAR2(8) DEFAULT '--;/*v1*/' NOT NULL);
			"""))).isEmpty();
	}

	@Test
	void identifiesQuotedAndAddedReservedNamesWithoutReadingLiterals() {
		List<String> violations = new ArrayList<>();
		SqlReservedWordGuardTest.scanSql("s1", """
			CREATE /* v1 */ TABLE "order" (id BIGINT, [level] INT);
			GO
			ALTER TABLE t ADD k1 VARCHAR(32) DEFAULT 'size', ADD "type" INT;
			""", violations);
		assertThat(violations).hasSize(3).anyMatch(v -> v.contains("table order"))
			.anyMatch(v -> v.contains("order.level")).anyMatch(v -> v.contains("t.type"));
		violations.clear();
		SqlReservedWordGuardTest.scanSql("s1", """
			CREATE TABLE undo_log (context VARCHAR(32) DEFAULT 'CREATE TABLE "order" (id INT);');
			ALTER TABLE flow_user ADD "type" INT;
			""", violations);
		assertThat(violations).isEmpty();
	}

	@ParameterizedTest
	@ValueSource(strings = {"(k1)", "(k1, is_deleted)", "(k1) WHERE is_deleted = 1",
		"(k1) WHERE 1 = is_deleted", "(k1) WHERE 0 = k1",
		"(k1) WHERE is_deleted = 0 OR k1 = 1", "(k1) WHERE k1 = 'is_deleted = 0'",
		"(CASE WHEN is_deleted = 0 THEN k1 END, k2)",
		"(CASE WHEN is_deleted = 0 THEN k1 ELSE k1 END)"})
	void rejectsUnprotectedUniqueKeys(String suffix) {
		var index = parse("s1", "CREATE UNIQUE INDEX i1 ON t " + suffix).indexes().getFirst();
		assertThat(index.unique()).isTrue();
		assertThat(protectedKey(index)).isFalse();
	}

	@Test
	void acceptsPartialAndFunctionalKeysInProceduralWrappers() {
		var script = parse("s1", """
			DO $$ BEGIN
				EXECUTE 'CREATE UNIQUE INDEX i1 ON t (k1) WHERE is_deleted = 0 AND k1 IS NOT NULL';
			END $$;
			BEGIN
				CREATE UNIQUE INDEX i2 ON t (
					(CASE WHEN is_deleted = 0 THEN k1 END),
					(CASE WHEN (is_deleted = 0) AND k2 <> '' THEN k2 END));
			END;
			/
			""");
		assertThat(script.indexes()).hasSize(2).allMatch(IndexAst::unique)
			.allMatch(SqlAstMigrationGuardTest::protectedKey);
	}

	@ParameterizedTest
	@ValueSource(strings = {"CREATE TABLE t (id INT", "ALTER TABLE t ADD (", "CREATE INDEX i1 ON t (",
		"DO $$ BEGIN EXECUTE 'CREATE UNIQUE INDEX i1 ON t (k1) WHERE ('; END $$;"})
	void rejectsUnparseableDdl(String sql) {
		assertThatThrownBy(() -> parse("s1", sql)).isInstanceOf(AssertionError.class).hasMessageContaining("s1:1");
	}
}
