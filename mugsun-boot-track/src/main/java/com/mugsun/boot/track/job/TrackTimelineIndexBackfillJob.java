package com.mugsun.boot.track.job;

import com.mugsun.boot.demo.ConditionalOnNotDemo;

import cn.hutool.core.util.IdUtil;
import com.mugsun.boot.track.TrackDS;
import com.mugsun.boot.track.TrackSchemaAdapter;
import com.mugsun.boot.track.job.TrackTimelineIndexes.IndexSpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import jakarta.annotation.PreDestroy;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 时间线 (ts, id) 索引后台补建：给 T4 跳过的存量非空分区逐个 CREATE INDEX CONCURRENTLY → 校验 indisvalid → ATTACH。
 * <ul>
 *   <li><b>调度</b>：复用 {@link TrackPartitionJob} 的每小时 tick（{@link #runIfDue()}），提交到本类单线程执行器，
 *   不占用 Spring 调度线程；同一时刻本节点最多一轮。</li>
 *   <li><b>开关</b>：mugsun.track.timeline-index.backfill-enabled（默认 true）。</li>
 *   <li><b>低峰</b>：只在 window-start..window-end（默认北京时间 02:00–06:00）内<b>开始</b>新分区；单个分区建到一半不中断。</li>
 *   <li><b>互斥</b>：与 T4、TrackPartitionJob 共用 {@code pg_advisory_lock(hashtext('track_timeline_index'))}（会话级，
 *   不支持 PgBouncer transaction pooling）；取不到即跳过（多节点只有一个在跑）。</li>
 *   <li><b>进度</b>：每完成一个分区写 track_rollup_cursor（job_key={@value #JOB_KEY}，app_key=分区名，last_bucket=完成时间）；
 *   未完成的分区下次 tick 从 pg_index 现状续上（中断留下的 invalid 子索引会先 DROP 再重建）。</li>
 *   <li><b>关停</b>：{@link #shutdown()}（@PreDestroy）置停止标志、cancel 正在执行的语句、shutdownNow 执行器；
 *   停顿被中断即退出，不再开始下一个分区。</li>
 *   <li><b>超时</b>：本会话 {@code SET statement_timeout = 0}（单个分区可能跑很久），结束时 RESET 还给连接池。</li>
 * </ul>
 */
@Component
@TrackDS
@ConditionalOnNotDemo
public class TrackTimelineIndexBackfillJob {

	private static final Logger log = LoggerFactory.getLogger(TrackTimelineIndexBackfillJob.class);

	/** 进度表 job_key */
	public static final String JOB_KEY = "timeline_index";

	/** 一轮结果 */
	public enum Status { DISABLED, OUTSIDE_WINDOW, ALREADY_RUNNING, LOCK_BUSY, NOTHING_TO_DO, DONE, PAUSED_WINDOW, PARTIAL, STOPPED }

	public record Result(Status status, List<String> built, List<String> failed) {
		public Result {
			built = built == null ? List.of() : List.copyOf(built);
			failed = failed == null ? List.of() : List.copyOf(failed);
		}
	}

	private final DataSource dataSource;
	private final JdbcTemplate jdbc;
	private final TrackTimelineIndexProperties props;
	private final AtomicBoolean running = new AtomicBoolean(false);
	private volatile ExecutorService executor = newExecutor();

	private static ExecutorService newExecutor() {
		return Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "track-timeline-index-backfill");
		t.setDaemon(true);
		return t;
	});
	}
	private volatile Clock clock = Clock.systemUTC();
	/** 关停标志：置位后不再开始新分区 */
	private volatile boolean stopping;
	/** 当前正在执行的语句（关停时 cancel） */
	private final AtomicReference<Statement> current = new AtomicReference<>();

	public TrackTimelineIndexBackfillJob(DataSource dataSource, TrackTimelineIndexProperties props) {
		this.dataSource = dataSource;
		this.jdbc = new JdbcTemplate(dataSource);
		this.props = props;
	}

	/** 测试用：固定时钟 */
	public void setClock(Clock clock) {
		this.clock = clock;
	}

	/** 由 TrackPartitionJob 每小时 tick 调用：开关/时段满足则异步跑一轮（不阻塞调度线程）；MySQL 非分区模式跳过 */
	public void runIfDue() {
		if (!TrackSchemaAdapter.supportsPartitionDdl(dataSource) || stopping || !props.isBackfillEnabled()
			|| !inWindow() || running.get()) {
			return;
		}
		executor.submit(() -> {
			try {
				runNow(TrackTimelineIndexes.TIMELINE);
			} catch (RuntimeException e) {
				log.warn("时间线索引后台补建异常（下次 tick 重试）：{}", e.getMessage());
			}
		});
	}

	/** 同步跑一轮（测试/手动触发用）；specs 默认 {@link TrackTimelineIndexes#TIMELINE} */
	public Result runNow(List<IndexSpec> specs) {
		if (!TrackSchemaAdapter.supportsPartitionDdl(dataSource)) {
			return new Result(Status.NOTHING_TO_DO, null, null);
		}
		if (!props.isBackfillEnabled()) {
			return new Result(Status.DISABLED, null, null);
		}
		if (!inWindow()) {
			return new Result(Status.OUTSIDE_WINDOW, null, null);
		}
		if (stopping) {
			return new Result(Status.STOPPED, null, null);
		}
		if (!running.compareAndSet(false, true)) {
			return new Result(Status.ALREADY_RUNNING, null, null);
		}
		try {
			Result r = jdbc.execute((ConnectionCallback<Result>) conn -> backfill(conn, specs));
			if (r.status() != Status.NOTHING_TO_DO) {
				log.info("时间线索引后台补建：{}，新建 {}，失败 {}", r.status(), r.built(), r.failed());
			}
			return r;
		} finally {
			running.set(false);
		}
	}

	/** 在给定连接上跑一轮（测试用：验证会话级设置；不检查开关/时段） */
	public Result runOn(Connection conn, List<IndexSpec> specs) throws SQLException {
		if (!running.compareAndSet(false, true)) {
			return new Result(Status.ALREADY_RUNNING, null, null);
		}
		try {
			return backfill(conn, specs);
		} finally {
			running.set(false);
		}
	}

	private Result backfill(Connection conn, List<IndexSpec> specs) throws SQLException {
		if (!TrackSchemaAdapter.supportsPartitionDdl(conn)) {
			return new Result(Status.NOTHING_TO_DO, null, null);
		}
		if (!conn.getAutoCommit()) {
			conn.setAutoCommit(true);
		}
		if (!TrackTimelineIndexes.tryLock(conn)) {
			return new Result(Status.LOCK_BUSY, null, null);
		}
		List<String> built = new ArrayList<>();
		List<String> failed = new ArrayList<>();
		try (Statement st = conn.createStatement()) {
			// 单个分区 CONCURRENTLY 可能跑很久：本会话不设语句超时（结束时 RESET，见 finally）
			st.execute("SET statement_timeout = 0");
		}
		try {
			List<String> todo = new ArrayList<>();
			for (String partition : TrackTimelineIndexes.partitions(conn)) {
				if (!TrackTimelineIndexes.partitionReady(conn, partition, specs)) {
					todo.add(partition);
				}
			}
			if (todo.isEmpty()) {
				return new Result(Status.NOTHING_TO_DO, null, null);
			}
			for (int i = 0; i < todo.size(); i++) {
				String partition = todo.get(i);
				if (stopping) {
					return new Result(Status.STOPPED, built, failed);
				}
				if (i > 0) {
					if (!inWindow()) {
						return new Result(Status.PAUSED_WINDOW, built, failed);
					}
					if (!sleep(props.getPauseMillis()) || stopping) {
						return new Result(Status.STOPPED, built, failed);
					}
				}
				try {
					long t0 = System.currentTimeMillis();
					TrackTimelineIndexes.ensurePartition(conn, partition, specs, false, current::set);
					recordProgress(conn, partition);
					built.add(partition);
					log.info("时间线索引后台补建：分区 {} 完成（{} ms）", partition, System.currentTimeMillis() - t0);
				} catch (SQLException e) {
					if (stopping) {
						log.warn("时间线索引后台补建：关停中断分区 {}（下次运行时重建）", partition);
						return new Result(Status.STOPPED, built, failed);
					}
					failed.add(partition);
					log.warn("时间线索引后台补建：分区 {} 失败，下次重试：{}", partition, e.getMessage());
				}
			}
		} finally {
			try (Statement st = conn.createStatement()) {
				st.execute("RESET statement_timeout");
			} catch (SQLException e) {
				log.debug("RESET statement_timeout 失败（连接可能已被取消）：{}", e.getMessage());
			}
			TrackTimelineIndexes.unlock(conn);
		}
		return new Result(failed.isEmpty() ? Status.DONE : Status.PARTIAL, built, failed);
	}

	/** 进度：每完成一个分区 upsert 一行 */
	private void recordProgress(Connection conn, String partition) throws SQLException {
		Timestamp now = Timestamp.from(clock.instant());
		try (PreparedStatement ps = conn.prepareStatement(
			"INSERT INTO track_rollup_cursor (id, job_key, app_key, last_bucket, create_time, update_time)"
				+ " VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (job_key, app_key)"
				+ " DO UPDATE SET last_bucket = EXCLUDED.last_bucket, update_time = EXCLUDED.update_time")) {
			ps.setLong(1, IdUtil.getSnowflakeNextId());
			ps.setString(2, JOB_KEY);
			ps.setString(3, partition);
			ps.setTimestamp(4, now);
			ps.setTimestamp(5, now);
			ps.setTimestamp(6, now);
			ps.executeUpdate();
		}
	}

	boolean inWindow() {
		if (!props.isWindowEnabled()) {
			return true;
		}
		LocalTime now = clock.instant().atZone(ZoneId.of(props.getWindowZone())).toLocalTime();
		LocalTime s = props.windowStartTime();
		LocalTime e = props.windowEndTime();
		return s.isBefore(e) ? !now.isBefore(s) && now.isBefore(e) : !now.isBefore(s) || now.isBefore(e);
	}

	/** 关停：置标志 → cancel 正在执行的语句 → 中断执行器线程。中断的 CONCURRENTLY 会留下 invalid 索引，下次运行先删再建 */
	@PreDestroy
	public void shutdown() {
		stopping = true;
		Statement st = current.get();
		if (st != null) {
			try {
				st.cancel();
			} catch (SQLException e) {
				log.debug("取消时间线索引语句失败：{}", e.getMessage());
			}
		}
		executor.shutdownNow();
	}

	/** 测试用：关停后恢复（单例 bean 在同一上下文里复用） */
	public void resetForTest() {
		stopping = false;
		if (executor.isShutdown()) {
			executor = newExecutor();
		}
	}

	/** 是否有一轮正在执行 */
	public boolean isRunning() {
		return running.get();
	}

	public boolean isStopping() {
		return stopping;
	}

	/** 停顿；被中断返回 false（调用方退出，不开始下一个分区） */
	private static boolean sleep(long ms) {
		if (ms <= 0) {
			return true;
		}
		try {
			Thread.sleep(ms);
			return true;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		}
	}
}
