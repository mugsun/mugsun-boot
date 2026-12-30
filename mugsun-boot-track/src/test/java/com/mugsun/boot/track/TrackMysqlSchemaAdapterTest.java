package com.mugsun.boot.track;

import com.mugsun.boot.common.constant.TrackConstants;
import com.mugsun.boot.gen.SqlDialect;
import com.mugsun.boot.track.job.TrackJobGuard;
import com.mugsun.boot.track.job.TrackPartitionJob;
import com.mugsun.boot.track.job.TrackTimelineIndexBackfillJob;
import com.mugsun.boot.track.job.TrackTimelineIndexProperties;
import com.mugsun.boot.track.job.TrackTimelineIndexes;
import com.mybatisflex.core.datasource.FlexDataSource;
import db.track.migration.T4__track_event_timeline_index_partitions;
import io.micrometer.core.instrument.MeterRegistry;
import org.flywaydb.core.api.Location;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.time.YearMonth;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * MySQL 8 非分区埋点库方言适配守卫：
 * <ol>
 *   <li>方言迁移目录路由（MySQL/MariaDB → {@code classpath:db/track/migration-mysql}，PG/金仓/openGauss → {@code classpath:db/track/migration}）；</li>
 *   <li>MySQL 8 基线脚本表集合与 PG 100% 对齐、零 PG 专属语法、含 InnoDB + utf8mb4 + 复合索引；</li>
 *   <li>分区维护任务与 T4 分区索引迁移在 MySQL 上安全空转（零 DDL 执行）。</li>
 * </ol>
 */
class TrackMysqlSchemaAdapterTest {

	private static final Pattern CREATE_TABLE = Pattern.compile(
		"(?im)^\\s*CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?`?([a-z0-9_]+)`?\\s*(.*)");
	private static final Pattern ALTER_ADD_COL = Pattern.compile(
		"(?im)^\\s*ALTER\\s+TABLE\\s+([a-z0-9_]+)\\s+ADD\\s+COLUMN\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?([a-z0-9_]+)\\b");

	@Test
	void finalTrackUrlRejectsMysqlEvenWithoutFlyway() throws Exception {
		var env = new MockEnvironment()
			.withProperty("mybatis-flex.datasource.primary.url", "jdbc:mysql://db/main")
			.withProperty("mybatis-flex.datasource.primary.username", "test")
			.withProperty("mybatis-flex.datasource.primary.password", "")
			.withProperty("mybatis-flex.datasource.track.url", "jdbc:mysql://db/mugsun_track");
		var config = new TrackFlywayConfig();
		for (String enabled : List.of("true", "false")) {
			env.setProperty("mugsun.track.flyway-enabled", enabled);
			assertThatThrownBy(() -> config.trackFlywayInitializer(env)).isInstanceOf(IllegalStateException.class)
				.hasMessageContainingAll("MySQL", "PostgreSQL", "mugsun.track.enabled=false")
				.hasMessageNotContaining("jdbc:");
		}
		env.setProperty("mybatis-flex.datasource.track.url", "jdbc:postgresql://pg/mugsun_track");
		assertThat(config.trackFlywayInitializer(env).database()).isEqualTo("mugsun_track");
	}

	@Test
	void verifyRoutedTrackConnectionBeforeConsumerStarts() throws Exception {
		var primary = mock(DriverManagerDataSource.class);
		var track = mock(DriverManagerDataSource.class);
		when(primary.getUrl()).thenReturn("jdbc:mysql://db/main");
		when(track.getUrl()).thenReturn("jdbc:postgresql://pg/track");
		FlexDataSource flex = new FlexDataSource("primary", primary);
		assertThatThrownBy(() -> new TrackWriteDialectGuard(flex)).isInstanceOf(IllegalStateException.class);
		flex.addDataSource(TrackConstants.DS_KEY, track);
		Connection mysql = mockConnection("jdbc:mysql://db/track", "MySQL");
		Connection postgres = mockConnection("jdbc:postgresql://pg/track", "PostgreSQL");
		when(track.getConnection()).thenReturn(mysql, postgres);
		assertThatThrownBy(() -> new TrackWriteDialectGuard(flex)).hasMessageContaining("MySQL");
		new TrackWriteDialectGuard(flex);
		verify(mysql).close();
		verify(postgres).close();
		verify(primary, never()).getConnection();
	}

	@Test
	void mysqlFamilyUrlsRouteToMysqlMigrationLocation() {
		assertThat(TrackSchemaAdapter.flywayLocations("jdbc:mysql://localhost:3306/mugsun_track"))
			.isEqualTo(TrackConstants.FLYWAY_LOCATIONS_MYSQL)
			.isEqualTo("classpath:db/track/migration-mysql");
		assertThat(TrackSchemaAdapter.flywayLocations("jdbc:mysql://db.prod:3306/mugsun_track?useSSL=false&serverTimezone=UTC"))
			.isEqualTo("classpath:db/track/migration-mysql");
		assertThat(TrackSchemaAdapter.flywayLocations("jdbc:mariadb://127.0.0.1:3306/mugsun_track"))
			.isEqualTo("classpath:db/track/migration-mysql");
		assertThat(TrackSchemaAdapter.dialectOfUrl("jdbc:mysql://localhost:3306/mugsun_track"))
			.isEqualTo(SqlDialect.MYSQL);
		assertThat(TrackSchemaAdapter.supportsPartitionDdl("jdbc:mysql://localhost:3306/mugsun_track")).isFalse();
	}

	@Test
	void pgKingbaseOpenGaussAndDefaultRouteToPgMigrationLocation() {
		for (String url : List.of(
			"jdbc:postgresql://localhost:5432/mugsun_track",
			"jdbc:kingbase8://db.example.internal:54321/mugsun_track",
			"jdbc:opengauss://db.example.internal:7654/mugsun_track",
			"",
			"   ")) {
			assertThat(TrackSchemaAdapter.flywayLocations(url))
				.as("url=%s", url)
				.isEqualTo(TrackConstants.FLYWAY_LOCATIONS)
				.isEqualTo("classpath:db/track/migration");
			assertThat(TrackSchemaAdapter.supportsPartitionDdl(url)).as("url=%s", url).isTrue();
		}
		assertThat(TrackSchemaAdapter.flywayLocations(null)).isEqualTo("classpath:db/track/migration");
		assertThat(TrackSchemaAdapter.supportsPartitionDdl((String) null)).isTrue();
	}

	@Test
	void flywayConfigSelectsMysqlDirectoryAndSkipsPgTransactionalLock() {
		FluentConfiguration mysqlCfg = TrackFlywayConfig.configureFlyway(
			new FluentConfiguration(), "jdbc:mysql://localhost:3306/mugsun_track?useSSL=false");
		List<String> mysqlLocs = Arrays.stream(mysqlCfg.getLocations()).map(Location::getDescriptor).toList();
		assertThat(mysqlLocs).containsExactly("classpath:db/track/migration-mysql");
		assertThat(mysqlCfg.getSqlMigrationPrefix()).isEqualTo("T");
		assertThat(mysqlCfg.getLockRetryCount()).isEqualTo(TrackFlywayConfig.FLYWAY_LOCK_RETRY_COUNT);
		assertThat(mysqlCfg.isPlaceholderReplacement()).isFalse();

		FluentConfiguration pgCfg = TrackFlywayConfig.configureFlyway(
			new FluentConfiguration(), "jdbc:postgresql://localhost:5432/mugsun_track");
		List<String> pgLocs = Arrays.stream(pgCfg.getLocations()).map(Location::getDescriptor).toList();
		assertThat(pgLocs).containsExactly("classpath:db/track/migration");
		assertThat(pgCfg.getSqlMigrationPrefix()).isEqualTo("T");
		assertThat(pgCfg.getLockRetryCount()).isEqualTo(TrackFlywayConfig.FLYWAY_LOCK_RETRY_COUNT);
	}

	@Test
	void derivedTrackUrlPreservesMysqlSchemeAndParams() throws Exception {
		// 验证 TrackDbUrlEnvironmentPostProcessor 派生 URL 时同样支持 MySQL 主库 URL
		java.lang.reflect.Method derive = com.mugsun.boot.track.config.TrackDbUrlEnvironmentPostProcessor.class
			.getDeclaredMethod("derive", String.class);
		derive.setAccessible(true);
		Object derived = derive.invoke(null, "jdbc:mysql://mysql.prod:3306/mugsun_biz?useSSL=false&serverTimezone=UTC");
		assertThat(derived).isEqualTo("jdbc:mysql://mysql.prod:3306/mugsun_track?useSSL=false&serverTimezone=UTC");
		assertThat(TrackSchemaAdapter.flywayLocations((String) derived)).isEqualTo("classpath:db/track/migration-mysql");
	}

	@Test
	void jdbcUrlHelpersParseReplaceAndMatchMysqlAndPgInstances() {
		String mysqlUrl = "jdbc:mysql://db.local:3306/mugsun_track?useSSL=false";
		assertThat(TrackFlywayConfig.parseDbName(mysqlUrl)).isEqualTo("mugsun_track");
		assertThat(TrackFlywayConfig.replaceDbName(mysqlUrl, "other_db"))
			.isEqualTo("jdbc:mysql://db.local:3306/other_db?useSSL=false");
		assertThat(TrackFlywayConfig.serverRootUrl(mysqlUrl))
			.isEqualTo("jdbc:mysql://db.local:3306/?useSSL=false");
		assertThat(TrackFlywayConfig.sameMysqlInstance(
			"jdbc:mysql://DB.Local:3306/mugsun_biz", mysqlUrl)).isTrue();
		assertThat(TrackFlywayConfig.sameMysqlInstance(
			"jdbc:postgresql://db.local:5432/mugsun_biz", mysqlUrl)).isFalse();
		assertThat(TrackFlywayConfig.samePgInstance(
			"jdbc:postgresql://pg:5432/biz", "jdbc:postgresql://pg:5432/mugsun_track")).isTrue();
		assertThat(TrackFlywayConfig.samePgInstance(
			"jdbc:postgresql://pg:5432/biz", mysqlUrl)).isFalse();
	}

	@Test
	void parseDbNameRejectsInjectionAndUnsupportedUrls() {
		assertThatThrownBy(() -> TrackFlywayConfig.parseDbName("jdbc:mysql://host:3306/bad-db"))
			.isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> TrackFlywayConfig.parseDbName("jdbc:mysql://host:3306/db;drop"))
			.isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> TrackFlywayConfig.parseDbName("jdbc:mysql://host:3306/"))
			.isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> TrackFlywayConfig.parseDbName("jdbc:h2:mem:test"))
			.isInstanceOf(IllegalStateException.class);
	}

	@Test
	void mysqlMigrationCoversEveryLogicalTableAndAddedColumnFromPgBaseline() throws IOException {
		String pgSql = readClasspath("db/track/migration/T1__baseline.sql");
		String mysqlSql = readClasspath("db/track/migration-mysql/T1__baseline.sql");

		Set<String> pgTables = logicalTables(pgSql);
		Set<String> mysqlTables = logicalTables(mysqlSql);

		assertThat(pgTables).as("PG 基线应含全部 17 张逻辑业务表").hasSize(17);
		assertThat(mysqlTables)
			.as("MySQL 基线必须包含 PG 基线的每一张逻辑业务表")
			.containsExactlyInAnyOrderElementsOf(pgTables);

		// 验证 PG 基线中通过 ALTER TABLE 追加的列在 MySQL 建表中全部落齐
		Matcher alt = ALTER_ADD_COL.matcher(pgSql);
		Set<String> addedCols = new LinkedHashSet<>();
		while (alt.find()) {
			addedCols.add(alt.group(2).toLowerCase());
		}
		assertThat(addedCols).isNotEmpty();
		for (String col : addedCols) {
			assertThat(mysqlSql).as("MySQL 基线应包含列 %s", col).containsPattern("(?i)\\b" + col + "\\b");
		}
	}

	@Test
	void mysqlMigrationHasZeroPostgresOnlySyntax() throws IOException {
		String mysqlSql = readClasspath("db/track/migration-mysql/T1__baseline.sql");
		List<String> forbidden = List.of(
			"PARTITION BY",
			"PARTITION OF",
			"JSONB",
			"TIMESTAMPTZ",
			"USING GIN",
			"USING BRIN",
			"::",
			"DO $$",
			"ON CONFLICT",
			"COMMENT ON",
			"ON ONLY",
			"GENERATED BY DEFAULT AS IDENTITY",
			"fillfactor",
			"track_event_default",
			"track_event_data_default");
		String upper = mysqlSql.toUpperCase();
		for (String token : forbidden) {
			assertThat(upper)
				.as("MySQL 迁移脚本禁止出现 PG 专属语法：%s", token)
				.doesNotContain(token.toUpperCase());
		}
	}

	@Test
	void mysqlMigrationUsesInnoDbUtf8mb4MysqlTypesAndCompositeIndexes() throws IOException {
		String mysqlSql = readClasspath("db/track/migration-mysql/T1__baseline.sql");
		assertThat(mysqlSql)
			.contains("ENGINE=InnoDB")
			.contains("DEFAULT CHARSET=utf8mb4")
			.contains("DATETIME(6)")
			.contains("JSON")
			.contains("LONGTEXT")
			.contains("AUTO_INCREMENT")
			.contains("app_release")
			.doesNotContain("`release`")
			.contains("INSERT IGNORE INTO track_app")
			.contains("ak_000000000000000000000001")
			.contains("ON track_event (app_key, received_at)")
			.contains("ON track_event (tenant_id, received_at)")
			.contains("ON track_event (app_key, event_name, received_at)")
			.contains("ON track_event (app_key, user_id, ts, id)")
			.contains("ON track_event (app_key, distinct_id, ts, id)")
			.contains("ON track_event_data (app_key, received_at)")
			.contains("ON track_session (tenant_id, start_time)");
	}

	@Test
	void dataSourceAndFlexDataSourceDetectMysqlTrackDialectWithoutOpeningSocket() {
		DriverManagerDataSource mysqlDs = new DriverManagerDataSource("jdbc:mysql://127.0.0.1:3306/mugsun_track", "u", "p");
		DriverManagerDataSource pgDs = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:5432/mugsun_biz", "u", "p");

		assertThat(TrackSchemaAdapter.isMysql(mysqlDs)).isTrue();
		assertThat(TrackSchemaAdapter.supportsPartitionDdl(mysqlDs)).isFalse();
		assertThat(TrackSchemaAdapter.isMysql(pgDs)).isFalse();
		assertThat(TrackSchemaAdapter.supportsPartitionDdl(pgDs)).isTrue();
		assertThat(TrackSchemaAdapter.isMysql((DataSource) null)).isFalse();

		// 混合部署：primary=PG, track=MySQL → FlexDataSource 优先读 track 子源
		FlexDataSource flex = new FlexDataSource("primary", pgDs);
		flex.addDataSource(TrackConstants.DS_KEY, mysqlDs);
		assertThat(TrackSchemaAdapter.isMysql(flex)).isTrue();
		assertThat(TrackSchemaAdapter.supportsPartitionDdl(flex)).isFalse();
	}

	@Test
	void connectionDialectDetectionSupportsUrlAndProductNameFallback() throws Exception {
		Connection mysqlByUrl = mockConnection("jdbc:mysql://localhost:3306/mugsun_track", "MySQL");
		assertThat(TrackSchemaAdapter.isMysql(mysqlByUrl)).isTrue();
		assertThat(TrackSchemaAdapter.supportsPartitionDdl(mysqlByUrl)).isFalse();

		Connection mariaByProduct = mockConnection(null, "MariaDB");
		assertThat(TrackSchemaAdapter.isMysql(mariaByProduct)).isTrue();
		assertThat(TrackSchemaAdapter.supportsPartitionDdl(mariaByProduct)).isFalse();

		Connection pgConn = mockConnection("jdbc:postgresql://localhost:5432/mugsun_track", "PostgreSQL");
		assertThat(TrackSchemaAdapter.isMysql(pgConn)).isFalse();
		assertThat(TrackSchemaAdapter.supportsPartitionDdl(pgConn)).isTrue();

		assertThat(TrackSchemaAdapter.isMysql((Connection) null)).isFalse();
	}

	@Test
	void partitionJobIsSafeNoOpOnMysql() throws Exception {
		DriverManagerDataSource mysqlDs = new DriverManagerDataSource("jdbc:mysql://127.0.0.1:3306/mugsun_track", "u", "p");
		TrackJobGuard guard = mock(TrackJobGuard.class);
		when(guard.withLockFailClosed(anyString(), any(), anyString())).thenAnswer(inv -> {
			Supplier<String> body = inv.getArgument(1);
			return body.get();
		});
		MeterRegistry metrics = mock(MeterRegistry.class);
		TrackTimelineIndexBackfillJob backfill = mock(TrackTimelineIndexBackfillJob.class);
		TrackPartitionJob job = new TrackPartitionJob(mysqlDs, guard, metrics, backfill);

		// tick / ensureMonthPartitions / maintainNow 全部跳过 PG 分区 DDL，不建连接、不抢锁、不打指标、不触发后台索引补建
		job.tick();
		verify(guard, never()).withLockFailClosed(anyString(), any(), anyString());
		verify(guard, never()).withLock(anyString(), any(), any());
		verifyNoInteractions(metrics, backfill);

		job.ensureMonthPartitions(YearMonth.of(2026, 12));
		String summary = job.maintainNow();
		assertThat(summary).contains("MySQL").contains("跳过");
		verifyNoInteractions(metrics, backfill);
	}

	@Test
	void partitionJobNeverExecutesSqlOnMockedMysqlDataSource() throws Exception {
		DataSource mysqlDs = mock(DataSource.class);
		Connection conn = mockConnection("jdbc:mysql://127.0.0.1:3306/mugsun_track", "MySQL");
		when(mysqlDs.getConnection()).thenReturn(conn);
		TrackPartitionJob job = new TrackPartitionJob(
			mysqlDs, mock(TrackJobGuard.class), mock(MeterRegistry.class), mock(TrackTimelineIndexBackfillJob.class));

		job.ensureMonthPartitions(YearMonth.of(2026, 12));
		verify(conn, never()).createStatement();
		verify(conn, never()).prepareStatement(anyString());
	}

	@Test
	void timelineIndexBackfillAndT4JavaMigrationSafelySkipMysql() throws Exception {
		DriverManagerDataSource mysqlDs = new DriverManagerDataSource("jdbc:mysql://127.0.0.1:3306/mugsun_track", "u", "p");
		TrackTimelineIndexProperties props = new TrackTimelineIndexProperties();
		props.setBackfillEnabled(true);
		props.setWindowEnabled(false);
		TrackTimelineIndexBackfillJob backfill = new TrackTimelineIndexBackfillJob(mysqlDs, props);

		TrackTimelineIndexBackfillJob.Result dsResult = backfill.runNow(TrackTimelineIndexes.TIMELINE);
		assertThat(dsResult.status()).isEqualTo(TrackTimelineIndexBackfillJob.Status.NOTHING_TO_DO);
		assertThat(dsResult.built()).isEmpty();
		assertThat(dsResult.failed()).isEmpty();

		Connection mysqlConn = mockConnection("jdbc:mysql://127.0.0.1:3306/mugsun_track", "MySQL");
		TrackTimelineIndexBackfillJob.Result connResult = backfill.runOn(mysqlConn, TrackTimelineIndexes.TIMELINE);
		assertThat(connResult.status()).isEqualTo(TrackTimelineIndexBackfillJob.Status.NOTHING_TO_DO);

		List<String> pending = T4__track_event_timeline_index_partitions.run(mysqlConn, TrackTimelineIndexes.TIMELINE);
		assertThat(pending).isEmpty();
		verify(mysqlConn, never()).createStatement();
		verify(mysqlConn, never()).prepareStatement(anyString());
	}

	private static Connection mockConnection(String url, String productName) throws Exception {
		Connection conn = mock(Connection.class);
		DatabaseMetaData meta = mock(DatabaseMetaData.class);
		when(conn.getMetaData()).thenReturn(meta);
		when(meta.getURL()).thenReturn(url);
		when(meta.getDatabaseProductName()).thenReturn(productName);
		return conn;
	}

	private static String readClasspath(String path) throws IOException {
		return new String(new ClassPathResource(path).getInputStream().readAllBytes(), StandardCharsets.UTF_8);
	}

	private static Set<String> logicalTables(String sql) {
		Set<String> tables = new LinkedHashSet<>();
		Matcher m = CREATE_TABLE.matcher(sql);
		while (m.find()) {
			String rest = m.group(2).toUpperCase();
			if (rest.contains("PARTITION OF")) {
				continue;
			}
			tables.add(m.group(1).toLowerCase());
		}
		return tables;
	}
}
