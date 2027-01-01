package com.mugsun.boot.track;

import cn.hutool.http.useragent.UserAgent;
import cn.hutool.http.useragent.UserAgentUtil;
import com.mugsun.boot.auth.IpRegionService;
import com.mugsun.boot.common.constant.TrackConstants;
import com.mugsun.boot.tenant.TenantContext;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.stream.IntStream;

/**
 * 埋点事件异步消费器：按会话分片，每片独占一个 FIFO 队列和一个虚拟线程。
 * <p><b>执行器纪律（严禁继承请求租户上下文）</b>：独立 {@code newVirtualThreadPerTaskExecutor}，
 * 刻意<em>不走</em> AsyncConfig 的 @Async 执行器、<em>不挂</em> TenantTaskDecorator——消费批跨租户混合，
 * 若继承发起请求的租户 ThreadLocal，租户行级上下文会污染其他租户事件的落库归属；
 * 每行 tenant_id 以事件自带值显式写，落库全程 {@link TenantContext#ignore} + {@link TrackDS} 语义包裹。
 * <p><b>批量</b>：200 条 / 500ms 双触发；批内同 session 先聚合再 upsert（避免单条 ON CONFLICT 自冲突）。
 * <p><b>背压</b>：队列上限 {@value TrackConstants#CONSUME_QUEUE_CAPACITY}，offer 失败 = 丢新 + dropped 计数
 * （宁可丢事件不拖垮 DB）。<b>失败重试</b>：DB 瞬断在本片原位重试，指数退避（1s 基数翻倍、30s 封顶），
 * 超 {@value TrackConstants#CONSUME_MAX_RETRY} 次丢弃 + 计数；进程重启时内存队列和在途批可能丢失，短租约过期后允许重送。数据本身被库拒收的事件不重试：拆批找出后单条丢弃 + 计数，同批其他事件照常落库。
 */
@Component
@DependsOn("trackWriteDialectGuard")
public class TrackEventConsumer {

	private static final Logger log = LoggerFactory.getLogger(TrackEventConsumer.class);

	// 跨片共享原有容量，流量偏斜时单个热点分片也能用满队列。
	private final Semaphore capacity = new Semaphore(TrackConstants.CONSUME_QUEUE_CAPACITY);
	private final List<LinkedBlockingQueue<TrackIngestEvent>> shards =
		IntStream.range(0, TrackConstants.CONSUME_THREAD_COUNT)
			.mapToObj(i -> new LinkedBlockingQueue<TrackIngestEvent>(TrackConstants.CONSUME_QUEUE_CAPACITY))
			.toList();
	private final CountDownLatch stopping = new CountDownLatch(1);
	/** 独立虚拟线程执行器：不挂 TenantTaskDecorator（见类 javadoc 执行器纪律） */
	private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

	private final TrackEventStore store;
	private final IpRegionService ipRegionService;
	private final TrackIngestMetrics metrics;
	private final TrackAlertService alertService;
	private final TrackErrorIssueService errorIssueService;

	public TrackEventConsumer(TrackEventStore store, IpRegionService ipRegionService, TrackIngestMetrics metrics,
							  TrackAlertService alertService, TrackErrorIssueService errorIssueService) {
		this.store = store;
		this.ipRegionService = ipRegionService;
		this.metrics = metrics;
		this.alertService = alertService;
		this.errorIssueService = errorIssueService;
	}

	/** 启动消费循环（2 个虚拟线程，小并发档；不占业务数据源连接池——落库走 track 池） */
	@PostConstruct
	void start() {
		for (var shard : shards) {
			executor.submit(() -> consumeLoop(shard));
		}
	}

	static int shardIndex(TrackIngestEvent event) {
		String key = event.getSessionId();
		if (key == null || key.isBlank()) {
			key = event.getDistinctId();
		}
		int hash = key != null && !key.isBlank() ? key.hashCode() : java.util.Objects.hashCode(event.getUserId());
		return Math.floorMod(hash, TrackConstants.CONSUME_THREAD_COUNT);
	}

	/** 与停机切换互斥。入队不等待空位，满时由调用方计数。 */
	public synchronized boolean offer(TrackIngestEvent event) {
		var shard = shards.get(shardIndex(event));
		if (stopping.getCount() == 0 || !capacity.tryAcquire()) {
			return false;
		}
		shard.add(event);
		return true;
	}

	private void consumeLoop(LinkedBlockingQueue<TrackIngestEvent> queue) {
		while (!Thread.currentThread().isInterrupted() && (stopping.getCount() != 0 || !queue.isEmpty())) {
			List<TrackIngestEvent> batch = new ArrayList<>(TrackConstants.CONSUME_BATCH_SIZE);
			try {
				try {
					collectBatch(queue, batch);
				} finally {
					// 许可只跟随队列中的事件，后续 poll 中断也要归还已经取走的部分。
					if (!batch.isEmpty()) {
						capacity.release(batch.size());
					}
				}
				if (!batch.isEmpty()) {
					flush(batch);
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				if (!batch.isEmpty()) {
					release(batch);
					metrics.dropped("persist_failed", batch.size());
				}
				return;
			} catch (RuntimeException e) {
				release(batch);
				log.error("埋点消费批处理异常", e);
			}
		}
	}

	private void collectBatch(LinkedBlockingQueue<TrackIngestEvent> queue, List<TrackIngestEvent> batch)
			throws InterruptedException {
		int limit = TrackConstants.CONSUME_BATCH_SIZE;
		long window = TimeUnit.MILLISECONDS.toNanos(TrackConstants.CONSUME_BATCH_WINDOW_MS);
		TrackIngestEvent first = queue.poll(window, TimeUnit.NANOSECONDS);
		if (first == null) {
			return;
		}
		batch.add(first);
		long deadline = System.nanoTime() + window;
		while (batch.size() < limit) {
			queue.drainTo(batch, limit - batch.size());
			long left = deadline - System.nanoTime();
			if (batch.size() == limit || left <= 0 || stopping.getCount() == 0) {
				break;
			}
			TrackIngestEvent next = queue.poll(left, TimeUnit.NANOSECONDS);
			if (next == null) {
				break;
			}
			batch.add(next);
		}
	}

	private static void release(List<TrackIngestEvent> events) {
		events.forEach(event -> event.lease.release());
	}

	/** 落库一批：富化（UA/IP 属地）→ 事件批量插（被库拒收的单条剔除）→ 会话聚合 upsert → identity/event_def upsert → lag 指标
	 *  → $error 告警评估 + 问题单 upsert（仅落库成功后；Quietly 非阻塞静默，任何异常不触发批次重试） */
	void flush(List<TrackIngestEvent> batch) {
		// 按输入行数推进，已去重和单条拒收的行也不能重试。回调只处理事务返回的新行。
		class Progress {
			int resolved;

			void advance(int count, List<TrackIngestEvent> fresh) {
				resolved += count;
				onPersisted(fresh);
			}

			List<TrackIngestEvent> pending() {
				return batch.subList(resolved, batch.size());
			}
		}
		var progress = new Progress();
		for (int attempt = 0; ; attempt++) {
			try {
				var pending = progress.pending();
				enrich(pending);
				persistWithSplit(pending, progress::advance);
				return;
			} catch (RuntimeException e) {
				var pending = progress.pending();
				log.warn("埋点落库失败，分片内重试：{}", e.getMessage());
				if (attempt >= TrackConstants.CONSUME_MAX_RETRY) {
					release(pending);
					metrics.dropped("retry_exhausted", pending.size());
					return;
				}
				// 在同一消费线程退避。不得异步回队，否则后到的同会话事件会越过失败批次。
				long backoff = Math.min(TrackConstants.CONSUME_RETRY_BACKOFF_BASE_MS << attempt,
					TrackConstants.CONSUME_RETRY_BACKOFF_MAX_MS);
				if (!awaitRetry(backoff)) {
					release(pending);
					metrics.dropped("persist_failed", pending.size());
					return;
				}
				pending.forEach(event -> event.setAttempts(event.getAttempts() + 1));
			}
		}
	}

	boolean awaitRetry(long backoff) {
		try {
			return !stopping.await(backoff, TimeUnit.MILLISECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		}
	}

	private void onPersisted(List<TrackIngestEvent> rows) {
		long now = System.currentTimeMillis();
		for (TrackIngestEvent e : rows) {
			try {
				metrics.lag(Duration.ofMillis(Math.max(0, now - e.getReceivedAtMs())));
			} catch (RuntimeException ex) {
				log.warn("埋点延迟指标记录失败", ex);
			}
			if (TrackConstants.EVENT_ERROR.equals(e.getEventName())) {
				alertService.evaluateQuietly(e);
				errorIssueService.upsertQuietly(e);
			}
		}
	}

	/**
	 * 每次 persistAll 独立提交。按从左到右的顺序逐段确认，连接异常仅向上抛出，
	 * 调用方由已确认的前缀定位重试起点。回调在事务和忽略租户的作用域之外执行。
	 */
	private void persistWithSplit(List<TrackIngestEvent> events,
			BiConsumer<Integer, List<TrackIngestEvent>> resolved) {
		List<TrackIngestEvent> fresh;
		try {
			fresh = TenantContext.ignore(() -> store.persistAll(events));
			settleLeases(events);
		} catch (RuntimeException e) {
			String state = rejectedDataState(e);
			if (state == null) {
				throw e;
			}
			if (events.size() > 1) {
				int mid = events.size() / 2;
				persistWithSplit(events.subList(0, mid), resolved);
				persistWithSplit(events.subList(mid, events.size()), resolved);
				return;
			}
			TrackIngestEvent bad = events.getFirst();
			bad.lease.release();
			metrics.dropped("persist_failed", 1);
			log.warn("埋点事件被数据库拒收（SQLState {}），已丢弃：appKey={} eventId={}", state, bad.getAppKey(), bad.getEventId());
			fresh = List.of();
		}
		resolved.accept(events.size(), fresh);
	}

	/** 独立批次返回时已提交。若参与外部事务，以最外层的最终结果为准。 */
	private static void settleLeases(List<TrackIngestEvent> events) {
		if (!TransactionSynchronizationManager.isSynchronizationActive()) {
			events.forEach(event -> event.lease.finish(TrackConstants.IDEMPOTENT_TTL_SECONDS));
			return;
		}
		var leases = events.stream().map(event -> event.lease).toList();
		TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
			@Override
			public void afterCompletion(int status) {
				if (status == STATUS_COMMITTED) {
					leases.forEach(lease -> lease.finish(TrackConstants.IDEMPOTENT_TTL_SECONDS));
				} else {
					leases.forEach(TrackDedupLease::release);
				}
			}
		});
	}

	List<TrackIngestEvent> persistBatch(List<TrackIngestEvent> events) {
		List<TrackIngestEvent> stored = new ArrayList<>();
		persistWithSplit(events, (count, fresh) -> stored.addAll(fresh));
		return stored;
	}

	/** 兼容旧名（单测在用）：等价于 {@link #persistBatch} */
	List<TrackIngestEvent> persistEvents(List<TrackIngestEvent> events) {
		return persistBatch(events);
	}

	/** 数据本身被库拒收时返回 SQLState（22 数据异常、23 约束冲突）；连接、超时等可重试的返回 null */
	private static String rejectedDataState(Throwable e) {
		for (Throwable t = e; t != null; t = t.getCause()) {
			if (t instanceof SQLException se) {
				for (SQLException s = se; s != null; s = s.getNextException()) {
					String state = s.getSQLState();
					if (state != null && (state.startsWith("22") || state.startsWith("23"))) {
						return state;
					}
				}
			}
		}
		return null;
	}

	/** 富化：UA 解析 browser/os/device（仅 web 平台，props 自报 device 优先）+ IP 属地；批内同 UA/IP 去重解析 */
	private void enrich(List<TrackIngestEvent> batch) {
		Map<String, UserAgent> uaCache = new HashMap<>();
		Map<String, String> regionCache = new HashMap<>();
		for (TrackIngestEvent e : batch) {
			String ua = e.getUserAgent();
			if (ua != null && !ua.isBlank()
				&& (e.getPlatform() == null || TrackConstants.PLATFORM_WEB.equalsIgnoreCase(e.getPlatform()))) {
				UserAgent agent = uaCache.computeIfAbsent(ua, u -> {
					try {
						return UserAgentUtil.parse(u);
					} catch (Exception ex) {
						return null;
					}
				});
				if (agent != null) {
					e.setBrowser(truncate(agent.getBrowser() == null ? null : agent.getBrowser().getName()));
					e.setOs(truncate(agent.getOs() == null ? null : agent.getOs().getName()));
					if (e.getDevice() == null) {
						e.setDevice(deviceOf(agent, ua));
					}
				}
			}
			if (e.getIp() != null && !e.getIp().isBlank()) {
				e.setIpRegion(regionCache.computeIfAbsent(e.getIp(), ipRegionService::resolve));
			}
		}
	}

	private String truncate(String s) {
		if (s == null) {
			return null;
		}
		return s.length() > TrackConstants.BROWSER_OS_MAX_LEN ? s.substring(0, TrackConstants.BROWSER_OS_MAX_LEN) : s;
	}

	/** 设备类型兜底（props 未自报时）：iPad/Tablet 关键字判平板，hutool isMobile 判手机，其余桌面 */
	private static String deviceOf(UserAgent agent, String ua) {
		String platformName = agent.getPlatform() == null ? "" : agent.getPlatform().getName();
		if ("iPad".equalsIgnoreCase(platformName) || ua.contains("Tablet")) {
			return TrackConstants.DEVICE_TABLET;
		}
		return agent.isMobile() ? TrackConstants.DEVICE_MOBILE : TrackConstants.DEVICE_DESKTOP;
	}

	/** 优先由各片消费者排空。超时或中断时只丢弃仍在队列中的事件，不重放在途写入。 */
	@PreDestroy
	void stop() {
		synchronized (this) {
			stopping.countDown();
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
			int dropped = 0;
			for (var shard : shards) {
				TrackIngestEvent event;
				while ((event = shard.poll()) != null) {
					event.lease.release();
					dropped++;
				}
			}
			if (dropped > 0) {
				capacity.release(dropped);
				metrics.dropped("persist_failed", dropped);
			}
		}
	}
}
