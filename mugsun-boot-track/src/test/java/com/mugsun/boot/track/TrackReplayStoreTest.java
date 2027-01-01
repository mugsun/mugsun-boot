package com.mugsun.boot.track;

import org.dromara.x.file.storage.core.FileInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.*;

class TrackReplayStoreTest {

	private final Connection connection = mock(Connection.class);
	private final TrackReplayStorage storage = mock(TrackReplayStorage.class);
	private final TrackReplayBlock block = new TrackReplayBlock();
	private final FileInfo planned = new FileInfo();
	private final ResultSet gate = mock(ResultSet.class);
	private final ResultSet reserveRow = mock(ResultSet.class);
	private final ResultSet lockRow = mock(ResultSet.class);
	private TrackReplayStore store;
	private PreparedStatement register, reserveRead, lockRead, session, replay, publish;

	private PreparedStatement statement(String prefix, ResultSet rows) throws Exception {
		PreparedStatement statement = mock(PreparedStatement.class);
		when(connection.prepareStatement(startsWith(prefix))).thenReturn(statement);
		when(statement.executeQuery()).thenReturn(rows);
		when(statement.executeUpdate()).thenReturn(1);
		return statement;
	}

	@BeforeEach
	void setUp() throws Exception {
		when(connection.getAutoCommit()).thenReturn(true);
		statement("SELECT pg_advisory_xact_lock", mock(ResultSet.class));
		statement("SELECT app_key, tenant_id, cleaning", gate);
		register = statement("INSERT INTO track_replay_block", null);
		reserveRead = mock(PreparedStatement.class);
		lockRead = mock(PreparedStatement.class);
		when(connection.prepareStatement(argThat(sql -> sql != null && sql.startsWith("SELECT block_state") && !sql.endsWith("FOR UPDATE"))))
			.thenReturn(reserveRead);
		when(connection.prepareStatement(argThat(sql -> sql != null && sql.startsWith("SELECT block_state") && sql.endsWith("FOR UPDATE"))))
			.thenReturn(lockRead);
		when(reserveRead.executeQuery()).thenReturn(reserveRow);
		when(lockRead.executeQuery()).thenReturn(lockRow);
		session = statement("INSERT INTO track_session ", null);
		replay = statement("INSERT INTO track_replay ", null);
		publish = statement("UPDATE track_replay_block SET block_state", null);
		store = new TrackReplayStore(new SingleConnectionDataSource(connection, true), false);
		block.setAppKey("app");
		block.setSessionId("session");
		block.setTenantId("000000");
		block.setSegmentId("page");
		block.setGzBytes(new byte[10]);
		planned.setPath("replay/app/197001/session/page/");
		planned.setFilename("0-abcdef123456.gz");
		planned.setPlatform("local");
		planned.setBasePath("");
		planned.setUrl(planned.getPath() + planned.getFilename());
		when(storage.plan(block)).thenReturn(planned);
		String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(block.getGzBytes()));
		for (ResultSet rs : new ResultSet[] {reserveRow, lockRow}) {
			when(rs.next()).thenReturn(true, false);
			when(rs.getInt("block_state")).thenReturn(0);
			when(rs.getLong("claim_id")).thenAnswer(inv -> block.claimId);
			when(rs.getString("content_sha256")).thenReturn(digest);
			when(rs.getString("storage_key")).thenReturn(planned.getUrl());
			when(rs.getString("storage_platform")).thenReturn("local");
			when(rs.getString("storage_base_path")).thenReturn("");
		}
	}

	@Test
	void commitsReservationBeforeUploadThenOpensSecondTxToPublishAtomically() throws Exception {
		store.persistBlock(block, storage, null);
		var order = inOrder(connection, register, reserveRead, storage, lockRead, session, replay, publish);
		order.verify(connection).setAutoCommit(false);
		order.verify(register).executeUpdate();
		order.verify(reserveRead).executeQuery();
		order.verify(connection).commit();
		order.verify(connection).setAutoCommit(true);
		// 事务外、无行锁上传对象
		order.verify(storage).save(eq(block), argThat(info -> "0-abcdef123456.gz".equals(info.getFilename())));
		// 第二短事务仅做行锁核验 + 汇总更新 + CAS 发布
		order.verify(connection).setAutoCommit(false);
		order.verify(lockRead).executeQuery();
		order.verify(session).executeUpdate();
		order.verify(replay).executeUpdate();
		order.verify(publish).executeUpdate();
		order.verify(connection).commit();
	}

	@Test
	void uploadFailureLeavesTx1CommittedWithoutOpeningTx2() throws Exception {
		doThrow(new IllegalStateException("s3 timeout")).when(storage).save(any(), any());
		assertThatThrownBy(() -> store.persistBlock(block, storage, null)).hasMessage("s3 timeout");
		verify(connection, times(1)).commit();
		verify(connection, never()).rollback();
		verify(lockRead, never()).executeQuery();
		verify(replay, never()).executeUpdate();
	}

	@Test
	void reclaimedDuringUploadPreventsPublishInTx2() throws Exception {
		when(lockRow.getInt("block_state")).thenReturn(2);
		store.persistBlock(block, storage, null);
		verify(storage).save(eq(block), any());
		verify(session, never()).executeUpdate();
		verify(replay, never()).executeUpdate();
		verify(publish, never()).executeUpdate();
	}

	@Test
	void publishedDuplicateNeverUploadsOrCountsAgain() throws Exception {
		when(register.executeUpdate()).thenReturn(0);
		when(reserveRow.getInt("block_state")).thenReturn(1);
		planned.setPath("replay/app/197002/session/page/");
		store.persistBlock(block, storage, null);
		verify(storage, never()).save(any(), any());
		verify(lockRead, never()).executeQuery();
		verify(session, never()).executeUpdate();
		verify(replay, never()).executeUpdate();
	}

	@Test
	void conflictingContentCannotOverwriteEvenAPendingObject() throws Exception {
		when(register.executeUpdate()).thenReturn(0);
		block.setGzBytes(new byte[] {42});
		store.persistBlock(block, storage, null);
		verify(storage, never()).save(any(), any());
		verify(lockRead, never()).executeQuery();
		verify(publish, never()).executeUpdate();
	}

	@Test
	void retryUsesOriginalMonthPlatformAndImmutableFilename() throws Exception {
		when(register.executeUpdate()).thenReturn(0);
		planned.setPath("replay/app/197002/session/page/");
		planned.setFilename("0-999999999999.gz");
		planned.setPlatform("other");
		planned.setUrl(planned.getPath() + planned.getFilename());
		store.persistBlock(block, storage, null);
		verify(storage).save(eq(block), argThat(info -> info.getPath().contains("/197001/")
			&& "local".equals(info.getPlatform()) && "0-abcdef123456.gz".equals(info.getFilename())));
		verify(replay).executeUpdate();
	}

	@Test
	void cleaningBlocksRegistrationAndUpload() throws Exception {
		when(gate.next()).thenReturn(true, false);
		when(gate.getInt("cleaning")).thenReturn(1);
		store.persistBlock(block, storage, null);
		verify(register, never()).executeUpdate();
		verify(storage, never()).save(any(), any());
	}

	@Test
	void summaryFailureLeavesCommittedReservationForRecovery() throws Exception {
		when(replay.executeUpdate()).thenThrow(new IllegalStateException("write failed"));
		assertThatThrownBy(() -> store.persistBlock(block, storage, null)).hasMessage("write failed");
		verify(connection).commit();
		verify(connection).rollback();
		verify(publish, never()).executeUpdate();
	}

	@Test
	void reservationFailureNeverUploads() throws Exception {
		when(register.executeUpdate()).thenThrow(new IllegalStateException("reserve failed"));
		assertThatThrownBy(() -> store.persistBlock(block, storage, null)).hasMessage("reserve failed");
		verify(storage, never()).save(any(), any());
		verify(connection).rollback();
	}

	@Test
	void terminalFailureFreezesOnlyItsExactUnpublishedObjectAndRetainsFailedCleanup() throws Exception {
		doThrow(new IllegalStateException("v1")).when(storage).save(any(), any());
		assertThatThrownBy(() -> store.persistBlock(block, storage, null)).hasMessage("v1");
		var frozen = mock(ResultSet.class);
		var claim = statement("UPDATE track_replay_block SET block_state = 2", frozen);
		var remove = statement("DELETE FROM track_replay_block", null);
		when(frozen.next()).thenReturn(true, false);
		when(frozen.getString(1)).thenReturn("v1");
		when(frozen.getString(2)).thenReturn("");
		when(storage.deleteBlock("v1", "", planned.getUrl())).thenReturn(false);
		store.abandon(block, storage);
		verify(connection).prepareStatement(contains("storage_key = ? AND content_sha256 = ? AND claim_id = ? AND block_state = 0 RETURNING"));
		verify(claim).setString(6, planned.getUrl());
		verify(claim).setObject(8, block.claimId);
		verify(storage).deleteBlock("v1", "", planned.getUrl());
		verify(remove, never()).executeUpdate();
	}

	@Test
	void takeoverDuringStorageIoPreventsStalePublishOrCancellation() throws Exception {
		when(lockRow.getLong("claim_id")).thenReturn(1L);
		org.assertj.core.api.Assertions.assertThat(store.persistBlock(block, storage, null)).isFalse();
		verify(session, never()).executeUpdate();
		verify(replay, never()).executeUpdate();
		verify(publish, never()).executeUpdate();
		var claim = statement("UPDATE track_replay_block SET block_state = 2", mock(ResultSet.class));
		store.abandon(block, storage);
		verify(claim).setObject(8, block.claimId);
		verify(storage, never()).deleteBlock(anyString(), anyString(), anyString());
	}

	@Test
	void retryAfterLostCommitResponseRecognizesItsOwnPublishedClaim() throws Exception {
		block.claimId = 1L;
		block.pendingStorageKey = planned.getUrl();
		when(register.executeUpdate()).thenReturn(0);
		when(reserveRow.getInt("block_state")).thenReturn(1);
		org.assertj.core.api.Assertions.assertThat(store.persistBlock(block, storage, null)).isTrue();
		verify(storage, never()).save(any(), any());
		verify(replay, never()).executeUpdate();
	}
}
