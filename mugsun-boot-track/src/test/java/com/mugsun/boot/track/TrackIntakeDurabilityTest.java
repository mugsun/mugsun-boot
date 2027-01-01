package com.mugsun.boot.track;

import com.mugsun.boot.auth.IpRegionService;
import com.mugsun.boot.common.constant.TrackConstants;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TrackIntakeDurabilityTest {
	private final TrackEventStore store = mock(TrackEventStore.class);
	private final TrackIngestMetrics metrics = mock(TrackIngestMetrics.class);
	private final TrackEventConsumer consumer = new TrackEventConsumer(store, mock(IpRegionService.class), metrics,
		mock(TrackAlertService.class), mock(TrackErrorIssueService.class)) {
		@Override
		boolean awaitRetry(long delay) {
			return true;
		}
	};

	private static TrackIngestEvent event() {
		var event = new TrackIngestEvent();
		event.setSessionId("s1");
		event.lease = mock(TrackDedupLease.class);
		return event;
	}

	@Test
	void shortClaimAndOwnerCheckedPromotionOnlyAfterDurableReturn() {
		var redis = mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS);
		var values = redis.opsForValue();
		String key = TrackConstants.IDEMPOTENT_KEY_PREFIX + "v1:s1";
		when(values.setIfAbsent(eq(key), anyString(), eq(Duration.ofSeconds(90)))).thenReturn(true);
		var row = event();
		row.lease = TrackDedupLease.acquire(redis, key, TrackDedupLease.DEFAULT_TTL);
		var owner = org.mockito.ArgumentCaptor.forClass(String.class);
		verify(values).setIfAbsent(eq(key), owner.capture(), eq(Duration.ofSeconds(90)));
		when(store.persistAll(anyList())).thenAnswer(inv -> {
			verify(redis, never()).execute(eq(TrackDedupLease.FINISH), anyList(), anyString(), anyString());
			return List.of(row);
		});
		consumer.flush(List.of(row));
		verify(redis).execute(TrackDedupLease.FINISH, List.of(key), owner.getValue(), "90000");
		assertThat(TrackDedupLease.FINISH.getScriptAsString()).contains("current ~= ARGV[1]", "'DEL'", "'EX'");
		consumer.stop();
	}

	@Test
	void failedSuffixReleasesOnlyUncommittedLeasesIncludingDataRejectionAndExhaustion() {
		var good = event();
		var bad = event();
		var pending = event();
		var rejected = new DataIntegrityViolationException("v1", new SQLException("v1", "22001"));
		when(store.persistAll(anyList())).thenAnswer(inv -> {
			List<TrackIngestEvent> rows = inv.getArgument(0);
			if (rows.contains(bad)) throw rejected;
			if (rows.contains(pending)) throw new IllegalStateException("v1");
			return rows;
		});
		consumer.flush(List.of(good, bad, pending));
		verify(good.lease).finish(90000);
		verify(good.lease, never()).release();
		verify(bad.lease).release();
		verify(pending.lease).release();
		verify(pending.lease, never()).finish(anyLong());
		assertThat(pending.getAttempts()).isEqualTo(TrackConstants.CONSUME_MAX_RETRY);
		verify(metrics).dropped("retry_exhausted", 1);
		consumer.stop();
	}

	@Test
	void shutdownReturnsUnflushedEventLeases() {
		var row = event();
		assertThat(consumer.offer(row)).isTrue();
		consumer.stop();
		verify(row.lease).release();
		assertThat(consumer.offer(row)).isFalse();
	}

	@Test
	void concurrentReplayRetriesAndFreshAdmissionsShareHardCapacityAndRefundOnShutdown() throws Exception {
		var replayStore = mock(TrackReplayStore.class);
		var storage = mock(TrackReplayStorage.class);
		var replay = new TrackReplayConsumer(storage, replayStore, metrics);
		when(replayStore.persistBlock(any(), eq(storage), isNull())).thenThrow(new IllegalStateException("v1"));
		var refunds = new AtomicInteger();
		int capacity = TrackConstants.REPLAY_QUEUE_CAPACITY;
		try (var pool = Executors.newFixedThreadPool(8)) {
			var calls = new java.util.ArrayList<java.util.concurrent.Future<?>>();
			for (int i = 0; i < 2 * capacity; i++) {
				var block = new TrackReplayBlock();
				block.refund = refunds::incrementAndGet;
				block.pendingStorageKey = "v1";
				calls.add(pool.submit(() -> replay.flush(block)));
			}
			for (var task : calls) task.get();
		}
		assertThat(refunds).hasValue(capacity);
		assertThat(replay.offer(new TrackReplayBlock())).isFalse();
		replay.stop();
		assertThat(refunds).hasValue(2 * capacity);
		verify(replayStore, times(2 * capacity)).abandon(any(), eq(storage));
		verify(metrics, times(capacity)).dropped("replay_queue_full", 1);
		assertThat(replay.offer(new TrackReplayBlock())).isFalse();
	}

	@Test
	void cleanupFailureCannotPreventTerminalReplayRefundAndDuplicateDoesNotConsumeQuota() {
		var replayStore = mock(TrackReplayStore.class);
		var storage = mock(TrackReplayStorage.class);
		var replay = new TrackReplayConsumer(storage, replayStore, metrics);
		var block = new TrackReplayBlock();
		block.setAttempts(TrackConstants.CONSUME_MAX_RETRY);
		block.lease = mock(TrackDedupLease.class);
		block.pendingStorageKey = "v1";
		var refunds = new AtomicInteger();
		block.refund = refunds::incrementAndGet;
		when(replayStore.persistBlock(block, storage, null)).thenThrow(new IllegalStateException("v1"));
		doThrow(new IllegalStateException("s1")).when(replayStore).abandon(block, storage);
		replay.flush(block);
		block.finish(false);
		verify(block.lease).release();
		verify(metrics).dropped("replay_retry_exhausted", 1);
		assertThat(refunds).hasValue(1);
		var duplicate = new TrackReplayBlock();
		duplicate.refund = refunds::incrementAndGet;
		replay.flush(duplicate);
		assertThat(refunds).hasValue(2);
		var success = new TrackReplayBlock();
		success.refund = refunds::incrementAndGet;
		success.lease = mock(TrackDedupLease.class);
		when(replayStore.persistBlock(success, storage, null)).thenReturn(true);
		replay.flush(success);
		verify(success.lease).finish(90000);
		assertThat(refunds).hasValue(2);
		replay.stop();
	}

	@Test
	void joinedTransactionSettlesItsLeasesOnlyAtCompletion() throws Exception {
		try (var db = new com.mugsun.boot.common.tx.JdbcTransactionFixture()) {
			var committed = event();
			var rolledBack = event();
			db.tx.executeWithoutResult(status -> {
				consumer.flush(List.of(committed));
				verifyNoInteractions(committed.lease);
			});
			verify(committed.lease).finish(90000);
			db.tx.executeWithoutResult(status -> {
				consumer.flush(List.of(rolledBack));
				verifyNoInteractions(rolledBack.lease);
				status.setRollbackOnly();
			});
			verify(rolledBack.lease).release();
			verify(rolledBack.lease, never()).finish(anyLong());
		} finally {
			consumer.stop();
		}
	}

	@Test
	void unsuccessfulRetryAfterAReservationAlsoCleansItsClaim() {
		var replayStore = mock(TrackReplayStore.class);
		var storage = mock(TrackReplayStorage.class);
		var replay = new TrackReplayConsumer(storage, replayStore, metrics);
		var block = new TrackReplayBlock();
		block.pendingStorageKey = "v1";
		block.setAttempts(1);
		block.lease = mock(TrackDedupLease.class);
		block.refund = mock(Runnable.class);
		replay.flush(block);
		replay.stop();
		verify(replayStore).abandon(block, storage);
		verify(block.refund).run();
		verify(block.lease).release();
	}
}
