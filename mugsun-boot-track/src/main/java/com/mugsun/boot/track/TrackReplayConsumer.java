package com.mugsun.boot.track;

import com.mugsun.boot.common.constant.TrackConstants;
import com.mugsun.boot.tenant.TenantContext;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Component;

import java.util.concurrent.DelayQueue;
import java.util.concurrent.Delayed;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 回放块异步消费器（{@link TrackEventConsumer} 同款范式）：内存有界队列 → 逐块落对象存储 + 元数据 upsert。
 * <p><b>执行器纪律</b>：独立 {@code newVirtualThreadPerTaskExecutor}，不走 @Async、不挂 TenantTaskDecorator——
 * 消费跨租户混合，严禁继承发起请求的租户上下文；每行 tenant_id 以块自带值显式写，
 * 落库全程 {@link TenantContext#ignore} + {@link TrackDS}（在 {@link TrackReplayStore} 类级）包裹。
 * <p><b>逐块处理不攒批</b>：回放量级远低于事件流（场景 B 约 0.1 块/秒），单线程保会话内块按到达序落储，
 * 首块建行语义（start_time/存储坐标取首块）因此确定。
 * <p>即到任务和退避任务共用容量与消费线程。终止时按对象键取消未发布预留并归还配额。
 * <p><b>背压</b>：队列满 offer 失败 = 丢新（摄入侧已删幂等键并回 503，SDK 会重发整块）。
 */
@Component
@DependsOn("trackWriteDialectGuard")
public class TrackReplayConsumer {

	private static final Logger log = LoggerFactory.getLogger(TrackReplayConsumer.class);

	private record Pending(TrackReplayBlock block, long deadline) implements Delayed {
		@Override
		public long getDelay(TimeUnit unit) {
			return unit.convert(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
		}

		@Override
		public int compareTo(Delayed other) {
			return Long.compare(deadline, ((Pending) other).deadline);
		}
	}

	private final DelayQueue<Pending> queue = new DelayQueue<>();
	/** 独立虚拟线程执行器：不挂 TenantTaskDecorator（见类 javadoc 执行器纪律） */
	private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
	private volatile boolean running = true;

	private final TrackReplayStorage storage;
	private final TrackReplayStore store;
	private final TrackIngestMetrics metrics;

	public TrackReplayConsumer(TrackReplayStorage storage, TrackReplayStore store, TrackIngestMetrics metrics) {
		this.storage = storage;
		this.store = store;
		this.metrics = metrics;
	}

	/** 启动消费循环（单线程，{@value TrackConstants#REPLAY_CONSUME_THREAD_COUNT}；不占业务连接池——落库走 track 池） */
	@PostConstruct
	void start() {
		for (int i = 0; i < TrackConstants.REPLAY_CONSUME_THREAD_COUNT; i++) {
			executor.submit(this::consumeLoop);
		}
	}

	public boolean offer(TrackReplayBlock block) {
		return schedule(block, 0);
	}

	/** 所有生产者共用这一个入口，检查容量与入队不可分割。 */
	private synchronized boolean schedule(TrackReplayBlock block, long delayMs) {
		return running && queue.size() < TrackConstants.REPLAY_QUEUE_CAPACITY
			&& queue.offer(new Pending(block, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMs)));
	}

	private void consumeLoop() {
		while (running) {
			try {
				Pending task = queue.poll(TrackConstants.CONSUME_BATCH_WINDOW_MS, TimeUnit.MILLISECONDS);
				if (task != null) {
					flush(task.block());
				}
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				return;
			} catch (RuntimeException ex) {
				log.error("回放任务收尾异常", ex);
			}
		}
	}

	void flush(TrackReplayBlock block) {
		boolean published;
		try {
			published = TenantContext.ignore(() -> store.persistBlock(block, storage,
				store.snapshotOfSession(block.getSessionId(), block.getAppKey())));
		} catch (RuntimeException ex) {
			int attempts = block.getAttempts() + 1;
			block.setAttempts(attempts);
			if (attempts > TrackConstants.CONSUME_MAX_RETRY) {
				discard(block, "replay_retry_exhausted");
				return;
			}
			long backoff = Math.min(TrackConstants.CONSUME_RETRY_BACKOFF_BASE_MS << (attempts - 1),
				TrackConstants.CONSUME_RETRY_BACKOFF_MAX_MS);
			if (!schedule(block, backoff)) {
				discard(block, running ? "replay_queue_full" : "replay_persist_failed");
			}
			return;
		}
		if (!published && block.pendingStorageKey != null) {
			// 先前尝试曾预留，重试遇到冻结或接管时仅回收自己仍持有的预留。
			discard(block, "replay_persist_failed");
		} else {
			block.finish(published);
		}
	}

	private void discard(TrackReplayBlock block, String reason) {
		boolean interrupted = Thread.interrupted();
		try {
			if (block.pendingStorageKey != null) {
				TenantContext.ignore(() -> store.abandon(block, storage));
			}
		} catch (RuntimeException ex) {
			log.warn("回放预留清理失败，交给定期回收任务");
		} finally {
			try {
				block.finish(false);
				metrics.dropped(reason, 1);
			} finally {
				if (interrupted) {
					Thread.currentThread().interrupt();
				}
			}
		}
	}

	@PreDestroy
	void stop() {
		synchronized (this) {
			running = false;
		}
		executor.shutdown();
		try {
			if (!executor.awaitTermination(3, TimeUnit.SECONDS)) {
				executor.shutdownNow();
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			executor.shutdownNow();
		} finally {
			// drainTo 只取到期项。逐项争取所有权，避免与在途消费重复结算。
			for (Pending task : queue.toArray(Pending[]::new)) {
				if (queue.remove(task)) {
					discard(task.block(), "replay_persist_failed");
				}
			}
		}
	}
}
