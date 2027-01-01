package com.mugsun.boot.track;

import com.mugsun.boot.common.tx.JdbcTransactionFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TrackEventStoreTest {

	private static TrackIngestEvent event(String app, String key, String path, long ts) {
		var event = new TrackIngestEvent();
		event.setAppKey(app);
		event.setSessionId(key);
		event.setDistinctId(key);
		event.setEventName(key);
		event.setIdentifyUserId(7L);
		event.setTsMs(ts);
		event.setUrlPath(path);
		return event;
	}

	@Test
	void compositeKeysKeepCollidingPairsSeparateAndInFirstSeenOrder() {
		var a = event("ab", "c", "/first", 1);
		var b = event("a", "bc", "/other", 1);
		var again = event("ab", "c", "/last", 1);
		again.setIdentifyUserId(8L);
		var batch = List.of(a, b, again);
		var sessions = TrackEventStore.aggregateSessions(batch);
		assertThat(sessions).extracting(TrackEventStore.SessionAggregate::appKey).containsExactly("ab", "a");
		assertThat(sessions).extracting(TrackEventStore.SessionAggregate::eventCount).containsExactly(2, 1);
		assertThat(TrackEventStore.bindingsOf(batch)).containsExactly(
			new TrackEventStore.IdentityBinding("ab", "c", 7L, null),
			new TrackEventStore.IdentityBinding("a", "bc", 7L, null));
		assertThat(TrackEventStore.eventDefsOf(batch)).containsExactly(
			new TrackEventStore.EventDefSeen("ab", "c", null),
			new TrackEventStore.EventDefSeen("a", "bc", null));
	}

	@Test
	void tiedEventsKeepFirstEntryAndLastNonNullExit() {
		var result = TrackEventStore.aggregateSessions(List.of(
			event("a", "s", "/first", 2), event("a", "s", "/last", 2), event("a", "s", null, 2))).getFirst();
		assertThat(result.entryPath()).isEqualTo("/first");
		assertThat(result.exitPath()).isEqualTo("/last");
	}

	@ParameterizedTest
	@NullAndEmptySource
	@ValueSource(strings = {" \t "})
	void missingPathKeepsExitAcrossBatchBoundaries(String path) throws Exception {
		verifyMissingPath(path, 100);
		verifyMissingPath(path, 101);
	}

	private static void verifyMissingPath(String path, long end) throws Exception {
		var first = event("a", "s", "/first", 100);
		var tail = event("a", "s", path, end);
		var together = TrackEventStore.aggregateSessions(List.of(first, tail)).getFirst();
		var left = TrackEventStore.aggregateSessions(List.of(first)).getFirst();
		var right = TrackEventStore.aggregateSessions(List.of(tail)).getFirst();
		assertThat(together.endTime()).isEqualTo(right.endTime());
		assertThat(together.durationMs()).isEqualTo((int) (end - 100));
		assertThat(together.exitPath()).isEqualTo("/first");
		assertThat(right.entryPath()).isNull();
		assertThat(right.exitPath()).isNull();

		try (var db = new JdbcTransactionFixture()) {
			db.jdbc.execute("create table track_session (exit_path varchar, end_time timestamp, event_count int default 1)");
			db.jdbc.execute("create table excluded (exit_path varchar, end_time timestamp)");
			db.jdbc.update("insert into track_session (exit_path, end_time) values (?, ?)", left.exitPath(), left.endTime());
			db.jdbc.update("insert into excluded values (?, ?)", right.exitPath(), right.endTime());
			var split = db.jdbc.queryForMap("select " + upsertExpression("exit_path", "referrer_domain")
				+ " as path, " + upsertExpression("end_time", "duration_ms")
				+ " as end_ts from track_session cross join excluded");
			assertThat(split.get("path")).isEqualTo(together.exitPath());
			assertThat(split.get("end_ts")).isEqualTo(java.sql.Timestamp.valueOf(together.endTime()));
		}
	}

	@Test
	void outOfOrderPathsUseLatestNonNullTimestampThenArrivalOrder() {
		var result = TrackEventStore.aggregateSessions(List.of(event("a", "s", null, 103),
			event("a", "s", "/first", 102), event("a", "s", "/last", 102),
			event("a", "s", "/older", 101))).getFirst();
		assertThat(result.exitPath()).isEqualTo("/last");
		assertThat(result.durationMs()).isEqualTo(2);
	}

	private static String upsertExpression(String column, String nextColumn) {
		String sql = TrackEventStore.SESSION_UPSERT;
		String prefix = " " + column + " = ";
		return sql.substring(sql.indexOf(prefix) + prefix.length(), sql.indexOf(", " + nextColumn + " = "));
	}

	@Test
	void equalTimestampSplitBatchesConvergeWithSingleBatch() throws Exception {
		var first = event("a", "s", "/first", 2);
		var last = event("a", "s", "/last", 2);
		var tail = event("a", "s", null, 2);
		var together = TrackEventStore.aggregateSessions(List.of(first, last, tail)).getFirst();
		// H2 直接执行生产 upsert 中两个 CASE 表达式，避免在测试中复制比较规则。
		String entry = upsertExpression("entry_path", "exit_path");
		String exit = upsertExpression("exit_path", "referrer_domain");
		try (var db = new JdbcTransactionFixture()) {
			db.jdbc.execute("create table track_session (entry_path varchar, exit_path varchar, start_time bigint, end_time bigint, event_count int default 1)");
			db.jdbc.execute("create table excluded (entry_path varchar, exit_path varchar, start_time bigint, end_time bigint)");
			db.jdbc.update("insert into track_session (entry_path, exit_path, start_time, end_time) values (?, ?, 2, 2)", first.getUrlPath(), first.getUrlPath());
			for (var next : List.of(last, tail, event("a", "s", "/older", 1))) {
				db.jdbc.update("delete from excluded");
				db.jdbc.update("insert into excluded values (?, ?, ?, ?)",
					next.getUrlPath(), next.getUrlPath(), next.getTsMs(), next.getTsMs());
				var row = db.jdbc.queryForMap("select " + entry + " as p1, " + exit + " as p2 from track_session cross join excluded");
				assertThat(row.get("p2")).isEqualTo(together.exitPath());
				assertThat(row.get("p1")).isEqualTo(next.getTsMs() == 2 ? together.entryPath() : "/older");
				db.jdbc.update("update track_session set entry_path = ?, exit_path = ?", row.get("p1"), row.get("p2"));
			}
		}
	}
}
