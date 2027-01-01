package com.mugsun.boot.track;

import com.mugsun.boot.common.tx.JdbcTransactionFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TrackScopedIdentityTest {
	private static final String T7 = "T7__track_application_scoped_identity.sql";

	@Test
	void bothDialectsReplaceOnlyTheReleasedGlobalKeysAndPreservePartitionColumn() throws Exception {
		var root = Path.of("src/main/resources/db/track");
		for (String dir : List.of("migration", "migration-mysql")) {
			var original = Files.readString(root.resolve(dir).resolve("T1__baseline.sql"));
			var sql = Files.readString(root.resolve(dir).resolve(T7)).replaceAll("\\s+", " ");
			assertThat(original).contains("uk_track_session_sid", "uk_replay_session");
			assertThat(sql).contains("uk_track_session_app_sid_active", "uk_track_replay_app_sid_active",
				"uk_track_event_app_id_received", "(app_key, event_id, received_at)", "track_sourcemap_gc", "ADD COLUMN claim_id BIGINT");
			if (dir.equals("migration")) {
				assertThat(original).contains("UNIQUE (event_id, received_at)", "PARTITION BY RANGE (received_at)");
				assertThat(sql).contains("DROP CONSTRAINT IF EXISTS track_event_event_id_received_at_key",
					"DROP INDEX IF EXISTS uk_track_session_sid", "DROP INDEX IF EXISTS uk_replay_session",
					"ON track_session (app_key, session_id) WHERE is_deleted = 0",
					"ON track_replay (app_key, session_id) WHERE is_deleted = 0")
					.doesNotContain("CONCURRENTLY", "DROP INDEX IF EXISTS track_event_event_id_received_at_key");
			} else {
				assertThat(original).contains("UNIQUE KEY uk_track_event_id_received (event_id, received_at)");
				assertThat(sql).contains("DROP INDEX uk_track_event_id_received", "DROP INDEX uk_track_session_sid",
					"DROP INDEX uk_replay_session");
				assertThat(sql.split("CASE WHEN is_deleted = 0 THEN app_key END", -1)).hasSize(3);
				assertThat(sql.split("CASE WHEN is_deleted = 0 THEN session_id END", -1)).hasSize(3);
			}
		}
		var replay = new TrackReplayStore(new org.springframework.jdbc.datasource.DriverManagerDataSource(), false);
		for (var name : List.of("replayUpsertSql", "sessionMarkReplaySql")) {
			assertThat((String) ReflectionTestUtils.getField(replay, name))
				.contains("ON CONFLICT (app_key, session_id) WHERE is_deleted = 0", "EXCLUDED.tenant_id");
		}
	}

	private static TrackIngestEvent event(String app, String id, long ts) {
		var e = new TrackIngestEvent();
		e.setAppKey(app);
		e.setTenantId(app);
		e.setSessionId("s1");
		e.setDistinctId(id);
		e.setEventId(id);
		e.setEventName(id);
		e.setIdentifyUserId(1L);
		e.setTsMs(ts);
		e.setReceivedAtMs(1);
		return e;
	}

	/** 模拟 JDBC 返回乱序的雪花 id。中间一行通过登记，但流水已存在。 */
	@Test
	void returningFiltersSessionIdentityAndDefinitionWritesWithoutMergingApps() throws Exception {
		Connection conn = mock(Connection.class);
		DatabaseMetaData metadata = mock(DatabaseMetaData.class);
		when(conn.getMetaData()).thenReturn(metadata);
		when(metadata.supportsBatchUpdates()).thenReturn(true);
		when(conn.getAutoCommit()).thenReturn(true);
		PreparedStatement sessions = mock(PreparedStatement.class);
		PreparedStatement bindings = mock(PreparedStatement.class);
		for (var ps : List.of(sessions, bindings)) {
			when(ps.getConnection()).thenReturn(conn);
			when(ps.executeBatch()).thenReturn(new int[] {1, 1});
		}
		when(conn.prepareStatement(startsWith("INSERT INTO track_session "))).thenReturn(sessions);
		when(conn.prepareStatement(startsWith("INSERT INTO track_identity "))).thenReturn(bindings);
		var registration = returning(conn, "track_event_dedup", 11, 1, 6);
		var flow = returning(conn, "track_event", 59, 1);
		var defs = returning(conn, "track_event_def", 1, 5);
		var a = event("v1", "s1", 1);
		var duplicate = event("v1", "tok-a", 2);
		var b = event("s1", "s1", 1);
		var store = new TrackEventStore(new SingleConnectionDataSource(conn, true), false);
		assertThat(store.persistAll(List.of(a, duplicate, b))).containsExactly(a, b);
		verify(registration).setString(2, "v1");
		verify(flow).setString(3, "v1");
		verify(flow).setString(61, "s1");
		verify(conn).prepareStatement(contains("ON CONFLICT (app_key, event_id, received_at) DO NOTHING RETURNING id"));
		verify(conn).prepareStatement(contains("ON CONFLICT (app_key, session_id) WHERE is_deleted = 0"));
		verify(sessions).setString(3, "v1");
		verify(sessions).setString(3, "s1");
		verify(sessions, times(2)).setInt(11, 1);
		verify(sessions, times(2)).addBatch();
		verify(bindings, times(2)).addBatch();
		verify(bindings, never()).setString(anyInt(), eq("tok-a"));
		verify(defs, never()).setString(anyInt(), eq("tok-a"));
		verify(conn).commit();
	}

	private static PreparedStatement returning(Connection conn, String table, int... positions) throws Exception {
		var ps = mock(PreparedStatement.class);
		when(conn.prepareStatement(startsWith("INSERT INTO " + table + " "))).thenReturn(ps);
		Map<Integer, Long> ids = new HashMap<>();
		doAnswer(inv -> ids.put(inv.getArgument(0), inv.getArgument(1))).when(ps).setLong(anyInt(), anyLong());
		var rs = mock(ResultSet.class);
		var cursor = new AtomicInteger(-1);
		when(ps.executeQuery()).thenReturn(rs);
		when(rs.next()).thenAnswer(inv -> cursor.incrementAndGet() < positions.length);
		when(rs.getLong(1)).thenAnswer(inv -> ids.get(positions[cursor.get()]));
		return ps;
	}

	private static String expr(String name, String next) {
		var sql = TrackEventStore.SESSION_UPSERT;
		String marker = " " + name + " = ";
		return sql.substring(sql.indexOf(marker) + marker.length(), sql.indexOf(", " + next + " = "));
	}

	@ParameterizedTest
	@ValueSource(ints = {-30, 0, 30})
	void firstRealBatchReplacesSyntheticTimesAndRepairsIdentityInEitherArrivalOrder(int replayDays) throws Exception {
		try (var db = new JdbcTransactionFixture()) {
			String schema = "(distinct_id varchar, event_count int, entry_path varchar, exit_path varchar,"
				+ " start_time timestamp, end_time timestamp, duration_ms int, has_replay int)";
			db.jdbc.execute("create table track_session " + schema);
			db.jdbc.execute("create table excluded " + schema);
			var start = LocalDateTime.of(2000, 1, 1, 0, 0);
			var end = start.plusSeconds(2);
			var synthetic = start.plusDays(replayDays);
			db.jdbc.update("insert into track_session values ('', 0, '', null, ?, ?, 0, 1)", synthetic, synthetic);
			db.jdbc.update("insert into excluded values ('s1', 2, 'v1', 'v1', ?, ?, 2000, 0)", start, end);
			String projection = expr("distinct_id", "start_time") + " as did, " + expr("start_time", "end_time")
				+ " as began, " + expr("end_time", "duration_ms") + " as ended, "
				+ expr("duration_ms", "entry_path") + " as elapsed, " + expr("entry_path", "exit_path")
				+ " as entry, " + expr("exit_path", "referrer_domain") + " as last_path, "
				+ expr("event_count", "has_error") + " as cnt";
			var computed = db.jdbc.queryForMap("select " + projection
				+ ", track_session.has_replay as replayed from track_session cross join excluded");
			var replay = new TrackReplayStore(db.jdbc.getDataSource(), false);
			String mark = (String) ReflectionTestUtils.getField(replay, "sessionMarkReplaySql");
			String flag = mark.substring(mark.indexOf("has_replay = ") + 13, mark.indexOf(", update_time = now()"));
			var expected = db.jdbc.queryForMap("select distinct_id as did, start_time as began, end_time as ended,"
				+ " duration_ms as elapsed, entry_path as entry, exit_path as last_path, event_count as cnt, "
				+ flag + " as replayed from excluded track_session");
			assertThat(computed).isEqualTo(expected);
			db.jdbc.update("update track_session set event_count=1, distinct_id='tok-a', start_time=?, end_time=?", start, end);
			db.jdbc.update("update excluded set end_time=?", start.plusDays(26));
			var merged = db.jdbc.queryForMap("select " + projection + " from track_session cross join excluded");
			assertThat(merged.get("elapsed")).isEqualTo(Integer.MAX_VALUE);
			assertThat(merged.get("did")).isEqualTo("tok-a");
			assertThat(merged.get("entry")).isEqualTo("v1");
			assertThat(TrackEventStore.aggregateSessions(List.of(event("v1", "s1", 0),
				event("v1", "tok-a", Duration.ofDays(26).toMillis()))).getFirst().durationMs()).isEqualTo(Integer.MAX_VALUE);
		}
	}

	@ParameterizedTest
	@ValueSource(ints = {1, 30})
	void onlyTheWinningAppIsReturnedWhenAllClientIdsAndTimesAreIdentical(int winner) throws Exception {
		Connection conn = mock(Connection.class);
		var flow = returning(conn, "track_event", winner);
		var a = event("v1", "s1", 1);
		var b = event("s1", "s1", 1);
		var store = new TrackEventStore(new SingleConnectionDataSource(conn, true), false);
		assertThat(store.insertEvents(List.of(a, b))).containsExactly(winner == 1 ? a : b);
		verify(flow).setString(3, "v1");
		verify(flow).setString(32, "s1");
		verify(flow).setString(2, "s1");
		verify(flow).setString(31, "s1");
	}

	@Test
	void migrationKeepsRecursiveParentIndexAndBothMysqlFunctionalKeyParts() throws Exception {
		var root = Path.of("src/main/resources/db/track");
		String pg = Files.readString(root.resolve("migration").resolve(T7)).replaceAll("\\s+", " ");
		assertThat(pg).contains("CREATE UNIQUE INDEX IF NOT EXISTS uk_track_event_app_id_received "
			+ "ON track_event (app_key, event_id, received_at);")
			.doesNotContain("ON ONLY", "DROP INDEX IF EXISTS track_event_event_id_received_at_key");
		assertThat(TrackEventStore.SESSION_UPSERT).contains("ON CONFLICT (app_key, session_id) WHERE is_deleted = 0");
		String mysql = Files.readString(root.resolve("migration-mysql").resolve(T7)).replaceAll("\\s+", " ");
		for (String table : List.of("track_session", "track_replay")) {
			String old = table.equals("track_session") ? "uk_track_session_sid" : "uk_replay_session";
			assertThat(mysql).contains("ALTER TABLE " + table + " DROP INDEX " + old + ", ADD UNIQUE INDEX uk_"
				+ table + "_app_sid_active ( (CASE WHEN is_deleted = 0 THEN app_key END),"
				+ " (CASE WHEN is_deleted = 0 THEN session_id END) );");
		}
	}
}
