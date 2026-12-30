package com.mugsun.boot.track.job;

import com.mugsun.boot.track.TrackReplayStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class TrackReplayCleanJobTest {

	private final Connection connection = mock(Connection.class);
	private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
	private final TrackReplayStorage storage = mock(TrackReplayStorage.class);
	private final Map<String, Object> row = new HashMap<>(Map.of(
		"id", 1L, "app_key", "app", "session_id", "s", "tenant_id", "t", "legacy_last_seq", -1,
		"storage_key", "old/0.gz", "storage_platform", "local", "storage_base_path", ""));
	private TrackReplayCleanJob job;

	private Map<String, Object> block(int seq, int state) {
		Map<String, Object> entry = new HashMap<>(row);
		entry.put("segment_id", "page");
		entry.put("block_seq", seq);
		entry.put("storage_key", "page/" + seq + "-abcdef012345.gz");
		entry.put("block_state", state);
		return entry;
	}

	private void snapshot(List<Map<String, Object>> blocks) {
		when(jdbc.queryForList(startsWith("SELECT app_key, session_id"), eq("app"), eq("s"), eq("t")))
			.thenReturn(blocks);
	}

	@BeforeEach
	void setUp() throws Exception {
		when(connection.getAutoCommit()).thenReturn(true);
		job = new TrackReplayCleanJob(new SingleConnectionDataSource(connection, true), mock(TrackJobGuard.class), storage);
		ReflectionTestUtils.setField(job, "jdbc", jdbc);
		when(jdbc.queryForList(contains("FOR UPDATE"), eq(1L))).thenReturn(List.of(row));
		when(jdbc.update(contains("NOT EXISTS"), eq(1L), eq("app"), eq("s"), eq("t"))).thenReturn(1);
	}

	@Test
	void abandonedUploadStaysFencedUntilItsObjectIsGone() {
		when(jdbc.queryForList(contains("FOR UPDATE SKIP LOCKED"), anyInt())).thenReturn(List.of(block(4, 2)));
		when(storage.deleteBlock("local", "", "page/4-abcdef012345.gz")).thenReturn(false, true);
		assertThat(job.reclaimAbandoned()).isEqualTo(1);
		verify(jdbc, never()).update(startsWith("DELETE FROM track_replay_block"), any(Object[].class));
		assertThat(job.reclaimAbandoned()).isZero();
		verify(jdbc).update(contains("AND segment_id = ? AND block_seq = ?"), eq("app"), eq("s"),
			eq("t"), eq("page"), eq(4), eq("page/4-abcdef012345.gz"), eq(2));
	}

	@Test
	void inFlightUploadDefersTheEntireFreeze() {
		snapshot(List.of(block(0, 1), block(1, 0)));
		assertThat(job.cleanOne(row)).isNegative();
		verifyNoInteractions(storage);
		verify(jdbc, never()).update(startsWith("UPDATE track_replay SET cleaning"), eq(1L));
	}

	@Test
	void commitsFreezeBeforeIoAndOnlyForgetsConfirmedPrimaryKeys() throws Exception {
		snapshot(List.of(block(0, 1), block(1, 1)));
		when(storage.deleteBlock("local", "", "page/0-abcdef012345.gz")).thenReturn(true);
		when(storage.deleteBlock("local", "", "page/1-abcdef012345.gz")).thenReturn(false, true);
		assertThat(job.cleanOne(row)).isEqualTo(1);
		var order = inOrder(connection, jdbc, storage);
		order.verify(jdbc).update(startsWith("UPDATE track_replay SET cleaning"), eq(1L));
		order.verify(connection).commit();
		order.verify(storage).deleteBlock("local", "", "page/0-abcdef012345.gz");
		order.verify(jdbc).update(contains("AND segment_id = ? AND block_seq = ?"), eq("app"), eq("s"),
			eq("t"), eq("page"), eq(0), eq("page/0-abcdef012345.gz"), eq(1));
		verify(jdbc, never()).update(contains("NOT EXISTS"), any(Object[].class));
		snapshot(List.of(block(1, 1)));
		assertThat(job.cleanOne(row)).isZero();
		verify(storage).deleteBlock("local", "", "page/0-abcdef012345.gz");
		verify(storage, times(2)).deleteBlock("local", "", "page/1-abcdef012345.gz");
		verify(jdbc).update(contains("SET has_replay = 0"), eq("app"), eq("s"));
	}

	@Test
	void lateRegistrationPreventsClosingTheSession() {
		snapshot(List.of());
		when(jdbc.update(contains("NOT EXISTS"), eq(1L), eq("app"), eq("s"), eq("t"))).thenReturn(0);
		assertThat(job.cleanOne(row)).isNegative();
		verify(jdbc, never()).update(contains("SET has_replay = 0"), any(Object[].class));
	}

	@Test
	void legacyCursorAdvancesOnlyThroughConfirmedDeletions() {
		snapshot(List.of());
		row.put("legacy_last_seq", 2);
		when(storage.deleteBlock("local", "", "old/0.gz", 2)).thenReturn(true);
		assertThat(job.cleanOne(row)).isEqualTo(1);
		verify(jdbc).update(contains("SET legacy_last_seq"), eq(1), eq(1L), eq(2));
		verify(storage, never()).deleteBlock("local", "", "old/0.gz", 0);
	}
}
