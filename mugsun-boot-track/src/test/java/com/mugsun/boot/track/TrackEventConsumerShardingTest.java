package com.mugsun.boot.track;

import com.mugsun.boot.auth.IpRegionService;
import com.mugsun.boot.common.constant.TrackConstants;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class TrackEventConsumerShardingTest {

	private final TrackEventStore store = mock(TrackEventStore.class);
	private final TrackIngestMetrics metrics = mock(TrackIngestMetrics.class);
	private final TrackAlertService alerts = mock(TrackAlertService.class);
	private final TrackErrorIssueService issues = mock(TrackErrorIssueService.class);
	private final TrackEventConsumer consumer = new TrackEventConsumer(store, mock(IpRegionService.class),
		metrics, alerts, issues);

	@AfterEach
	void close() {
		consumer.stop();
	}

	private static TrackIngestEvent event(String session, int i) {
		TrackIngestEvent event = new TrackIngestEvent();
		event.setSessionId(session);
		event.setEventId(Integer.toString(i));
		event.setTsMs(1L);
		event.setReceivedAtMs(1L);
		return event;
	}

	@RepeatedTest(5)
	void simultaneousSessionsStayOrderedAcrossBatchBoundaries() throws Exception {
		int size = 3 * TrackConstants.CONSUME_BATCH_SIZE;
		var first = new ConcurrentLinkedQueue<String>();
		var second = new ConcurrentLinkedQueue<String>();
		var entered = new CountDownLatch(2);
		var done = new CountDownLatch(2 * size);
		var badBatch = new AtomicBoolean();
		when(store.persistAll(anyList())).thenAnswer(call -> {
			List<TrackIngestEvent> rows = call.getArgument(0);
			String key = rows.getFirst().getSessionId();
			entered.countDown();
			if (!entered.await(3, TimeUnit.SECONDS) || !Thread.currentThread().isVirtual()) {
				badBatch.set(true);
			}
			for (var row : rows) {
				if (!key.equals(row.getSessionId())) {
					badBatch.set(true);
				}
				("a".equals(key) ? first : second).add(row.getEventId());
				done.countDown();
			}
			return rows;
		});
		consumer.start();
		for (int i = 0; i < size; i++) {
			assertThat(consumer.offer(event("a", i))).isTrue();
			assertThat(consumer.offer(event("b", i))).isTrue();
		}
		assertThat(done.await(8, TimeUnit.SECONDS)).isTrue();
		assertThat(badBatch).isFalse();
		List<String> expected = IntStream.range(0, size).mapToObj(Integer::toString).toList();
		assertThat(first).containsExactlyElementsOf(expected);
		assertThat(second).containsExactlyElementsOf(expected);
	}

	@Test
	void failedFirstBatchCannotBeOvertakenByNextBatch() throws Exception {
		int size = 2 * TrackConstants.CONSUME_BATCH_SIZE;
		var seen = new ConcurrentLinkedQueue<String>();
		var fail = new AtomicBoolean(true);
		var done = new CountDownLatch(size);
		when(store.persistAll(anyList())).thenAnswer(call -> {
			List<TrackIngestEvent> rows = call.getArgument(0);
			if (fail.getAndSet(false)) {
				throw new IllegalStateException("retry");
			}
			for (var row : rows) {
				seen.add(row.getEventId());
				done.countDown();
			}
			return rows;
		});
		for (int i = 0; i < size; i++) {
			assertThat(consumer.offer(event("s", i))).isTrue();
		}
		consumer.start();
		assertThat(done.await(6, TimeUnit.SECONDS)).isTrue();
		assertThat(seen).containsExactlyElementsOf(IntStream.range(0, size).mapToObj(Integer::toString).toList());
	}

	@Test
	@SuppressWarnings("unchecked")
	void forcedStopDuringSecondPollReleasesBothCollectedAndStillQueuedPermits() throws Exception {
		var polling = new CountDownLatch(1);
		var queue = new LinkedBlockingQueue<TrackIngestEvent>() {
			@Override
			public TrackIngestEvent poll(long timeout, TimeUnit unit) throws InterruptedException {
				if (isEmpty()) {
					// 第一条已 poll、第二条已 drainTo。冻结在下一次 poll，第三条留在队列里。
					polling.countDown();
					new CountDownLatch(1).await();
				}
				return super.poll(timeout, unit);
			}
		};
		var first = event("s", 1);
		var shards = new ArrayList<>((List<LinkedBlockingQueue<TrackIngestEvent>>)
			ReflectionTestUtils.getField(consumer, "shards"));
		shards.set(TrackEventConsumer.shardIndex(first), queue);
		ReflectionTestUtils.setField(consumer, "shards", shards);
		var capacity = (Semaphore) ReflectionTestUtils.getField(consumer, "capacity");
		var executor = (ExecutorService) ReflectionTestUtils.getField(consumer, "executor");
		assertThat(consumer.offer(first)).isTrue();
		assertThat(consumer.offer(event("s", 2))).isTrue();
		consumer.start();
		assertThat(polling.await(3, TimeUnit.SECONDS)).isTrue();
		assertThat(consumer.offer(event("s", 3))).isTrue();
		assertThat(capacity.availablePermits()).isEqualTo(TrackConstants.CONSUME_QUEUE_CAPACITY - 3);

		// 让 awaitTermination 直接进入强制停机分支，不依赖定时休眠。
		Thread.currentThread().interrupt();
		try {
			consumer.stop();
		} finally {
			Thread.interrupted();
		}
		assertThat(executor.awaitTermination(3, TimeUnit.SECONDS)).isTrue();
		assertThat(queue).isEmpty();
		assertThat(capacity.availablePermits()).isEqualTo(TrackConstants.CONSUME_QUEUE_CAPACITY);
		assertThat(consumer.offer(event("s", 4))).isFalse();
		verify(metrics).dropped("persist_failed", 2);
		verify(metrics).dropped("persist_failed", 1);
		verifyNoInteractions(store);
	}

	@Test
	void interruptedRetryDropsOnlyTheSuffixAndCannotReleasePermitsTwice() throws Exception {
		var first = event("s", 1);
		var second = event("s", 2);
		var dropped = new CountDownLatch(1);
		doAnswer(call -> {
			dropped.countDown();
			return null;
		}).when(metrics).dropped("persist_failed", 1);
		when(store.persistAll(anyList()))
			.thenThrow(rejected("22001"))
			.thenReturn(List.of(first))
			.thenAnswer(call -> {
				Thread.currentThread().interrupt();
				throw new DataAccessResourceFailureException("retry");
			});
		assertThat(consumer.offer(first)).isTrue();
		assertThat(consumer.offer(second)).isTrue();
		consumer.start();
		assertThat(dropped.await(3, TimeUnit.SECONDS)).isTrue();
		consumer.stop();
		verify(metrics).lag(any());
		verify(metrics).dropped("persist_failed", 1);
		verifyNoMoreInteractions(metrics);
		var capacity = (Semaphore) ReflectionTestUtils.getField(consumer, "capacity");
		assertThat(capacity.availablePermits()).isEqualTo(TrackConstants.CONSUME_QUEUE_CAPACITY);
	}

	@Test
	void splitCommitsNotifyImmediatelyAndOnlyUnresolvedSuffixRetries() throws Exception {
		var rows = IntStream.range(0, 6).mapToObj(i -> event("s", i)).toList();
		var left = rows.subList(0, 3);
		var right = rows.subList(3, 6);
		var later = event("s", 6);
		later.setEventName(TrackConstants.EVENT_ERROR);
		// 左半再拆，0 被拒收、1 新写入、2 去重。右半第一次写入时连接断开。
		when(store.persistAll(anyList()))
			.thenThrow(rejected("22001"))
			.thenThrow(rejected("23505"))
			.thenThrow(rejected("23505"))
			.thenReturn(List.of(rows.get(1)))
			.thenAnswer(call -> {
				// 右半失败时同分片已收到下一条，必须等右半恢复并完成回调后才能写入。
				consumer.offer(later);
				throw new DataAccessResourceFailureException("retry", new SQLException("retry", "08001"));
			})
			.thenReturn(right)
			.thenReturn(List.of(later));
		var done = new CountDownLatch(1);
		doAnswer(call -> {
			done.countDown();
			return null;
		}).when(issues).upsertQuietly(later);
		for (var row : rows) {
			row.setEventName(TrackConstants.EVENT_ERROR);
			assertThat(consumer.offer(row)).isTrue();
		}
		consumer.start();
		assertThat(done.await(6, TimeUnit.SECONDS)).isTrue();
		consumer.stop();

		var order = inOrder(store, metrics, alerts, issues);
		order.verify(store).persistAll(rows);
		order.verify(store).persistAll(left);
		order.verify(store).persistAll(left.subList(0, 1));
		order.verify(metrics).dropped("persist_failed", 1);
		order.verify(store).persistAll(left.subList(1, 3));
		order.verify(metrics).lag(any());
		order.verify(alerts).evaluateQuietly(rows.get(1));
		order.verify(issues).upsertQuietly(rows.get(1));
		order.verify(store, times(2)).persistAll(right);
		for (var row : right) {
			order.verify(metrics).lag(any());
			order.verify(alerts).evaluateQuietly(row);
			order.verify(issues).upsertQuietly(row);
		}
		order.verify(store).persistAll(List.of(later));
		order.verify(metrics).lag(any());
		order.verify(alerts).evaluateQuietly(later);
		order.verify(issues).upsertQuietly(later);
		verifyNoMoreInteractions(store, metrics, alerts, issues);
		assertThat(rows).extracting(TrackIngestEvent::getAttempts).containsExactly(0, 0, 0, 1, 1, 1);
	}

	private static DataIntegrityViolationException rejected(String state) {
		return new DataIntegrityViolationException("rejected", new SQLException("rejected", state));
	}

	@Test
	void missingSessionUsesDistinctIdThenUserThenDefault() {
		var row = event(" ", 1);
		row.setDistinctId("a");
		row.setUserId(2L);
		assertThat(TrackEventConsumer.shardIndex(row)).isEqualTo(TrackEventConsumer.shardIndex(event("a", 2)));
		row.setSessionId(null);
		row.setDistinctId(null);
		assertThat(TrackEventConsumer.shardIndex(row)).isEqualTo(2 % TrackConstants.CONSUME_THREAD_COUNT);
		row.setUserId(null);
		assertThat(TrackEventConsumer.shardIndex(row)).isZero();
	}
}
