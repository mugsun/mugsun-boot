package com.mugsun.boot.track.job;

import com.mugsun.boot.demo.ConditionalOnNotDemo;

import com.mugsun.boot.common.constant.TrackConstants;
import com.mugsun.boot.track.TrackDS;
import com.mugsun.boot.track.TrackSchemaAdapter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 分区生命周期任务：月分区预建 + 到期清理 + 默认分区残留告警（track_event / track_event_data 共用节奏）。
 * <p><b>预建</b>：每日最多一轮幂等确保当月 + 次月分区存在（CREATE TABLE IF NOT EXISTS；
 * 设计触发点为每月 {@value TrackConstants#PARTITION_PREBUILD_DAY_OF_MONTH} 日起预建次月，实现按日幂等确保，
 * 兼容「25 日窗口期服务未运行/当月重启」的漏建场景；事件分区带 {@code WITH (fillfactor=100)} 追加不更新）。
 * <p><b>清理</b>：分区为全应用共享的月度物理单元，无法按应用粒度 DROP——故到期线取
 * {@code max(track_app.retention_days)}（最长保留应用决定分区存活），月分区上界整体早于到期线才
 * DETACH→DROP（默认不归档）；单应用更短保留期的差异由 L2 明细级清理承接（G105 起已由 TrackEventCleanJob 承接）。
 * <p><b>默认分区告警</b>：track_event_default / track_event_data_default 非空 = 预建失败或数据越界，
 * log 告警 + Micrometer 计数（{@value TrackConstants#METRIC_DEFAULT_PARTITION_ROWS}）。
 * 对「缺月后又显式 ensure」的路径，{@link #ensureMonthPartitions} 会先撤离该月 default 切片再建区。
 */
@Component
@TrackDS
@ConditionalOnNotDemo
public class TrackPartitionJob {

	private static final Logger log = LoggerFactory.getLogger(TrackPartitionJob.class);

	/** 分区名时间格式：track_event_2026_08 */
	private static final DateTimeFormatter PART_MONTH = DateTimeFormatter.ofPattern("yyyy_MM");
	/** 事件主表月分区名（DETACH/DROP 标识符来源 pg_catalog，仍正则校验双保险） */
	private static final Pattern EVENT_PART_NAME = Pattern.compile("^track_event_(\\d{4})_(\\d{2})$");
	/** EAV 表月分区名 */
	private static final Pattern EVENT_DATA_PART_NAME = Pattern.compile("^track_event_data_(\\d{4})_(\\d{2})$");

	private final DataSource dataSource;
	private final JdbcTemplate jdbc;
	private final TrackJobGuard guard;
	private final MeterRegistry metrics;
	private final TrackTimelineIndexBackfillJob timelineIndexBackfill;
	/** 上次维护日期（UTC；内存节流每日一轮，多节点各自节流 + 分布式锁兜底） */
	private volatile LocalDate lastMaintainDay;

	public TrackPartitionJob(DataSource dataSource, TrackJobGuard guard, MeterRegistry metrics,
							 TrackTimelineIndexBackfillJob timelineIndexBackfill) {
		this.dataSource = dataSource;
		this.jdbc = new JdbcTemplate(dataSource);
		this.guard = guard;
		this.metrics = metrics;
		this.timelineIndexBackfill = timelineIndexBackfill;
	}

	/** 每小时 tick：每日一轮维护（预建幂等，清理按到期线）；MySQL 非分区模式直接跳过 */
	@Scheduled(fixedDelay = TrackConstants.PARTITION_TICK_MS)
	public void tick() {
		if (guard.isSchedulingDisabled()) {
			return;
		}
		if (!TrackSchemaAdapter.supportsPartitionDdl(dataSource)) {
			return;
		}
		LocalDate today = LocalDate.now(ZoneOffset.UTC);
		if (lastMaintainDay == null || today.isAfter(lastMaintainDay)) {
			maintainNow();
		}
		// 时间线索引存量分区补建：复用本 tick，开关/低峰判断与执行都在补建任务内（异步，不占调度线程）
		timelineIndexBackfill.runIfDue();
	}

	/** 供 PowerJob 处理器/集成测试手动触发：立即执行一轮（不经节流；带分布式锁），返回执行摘要 */
	public String maintainNow() {
		// 分区预建/清理并发执行不安全（两实例同时撤离 default 同一切片会把同一批行插两遍）：
		// 锁服务不可用时跳过本轮，等下轮再跑，而不是无锁执行
		return guard.withLockFailClosed(TrackConstants.LOCK_PARTITION, this::doMaintain, "未获调度锁（他节点执行中或锁服务不可用），跳过本轮");
	}

	/** 一轮维护（package-private 供测试直调）：预建 → 清理 → 默认分区巡检；MySQL 非分区模式安全空转 */
	String doMaintain() {
		if (!TrackSchemaAdapter.supportsPartitionDdl(dataSource)) {
			lastMaintainDay = LocalDate.now(ZoneOffset.UTC);
			String summary = "埋点库为 MySQL 非分区模式，跳过分区维护";
			log.info(summary);
			return summary;
		}
		YearMonth current = YearMonth.now(ZoneOffset.UTC);
		ensureMonthPartitions(current);
		ensureMonthPartitions(current.plusMonths(1));
		int dropped = dropExpiredPartitions();
		checkDefaultPartitions();
		lastMaintainDay = LocalDate.now(ZoneOffset.UTC);
		String summary = "分区维护完成：确保 " + current + "/" + current.plusMonths(1) + " 分区存在，清理到期分区 " + dropped + " 个";
		log.info(summary);
		return summary;
	}

	/**
	 * 确保指定月份的两张月分区存在（幂等；public 供集成测试验证任意月份的预建/清理路径）。
	 * <p>MySQL 非分区模式直接返回（不执行 PG {@code CREATE TABLE ... PARTITION OF} DDL）。
	 * <p>若 {@code track_event_default} / {@code track_event_data_default} 已有落在该月
	 * 范围的行（预建滞后、跨月迟到写入），PG 会拒绝 {@code CREATE ... PARTITION OF}
	 *（{@code default partition ... would be violated}）。此时先把该月切片从 default
	 * 搬到临时表 → 建月分区 → 再写回父表落入新分区；其它月份的 default 残留仍只告警不搬。
	 */
	public void ensureMonthPartitions(YearMonth month) {
		if (!TrackSchemaAdapter.supportsPartitionDdl(dataSource)) {
			log.debug("埋点库为 MySQL 非分区模式，跳过创建月分区 {}", month);
			return;
		}
		LocalDate monthStart = month.atDay(1);
		LocalDate monthEnd = month.plusMonths(1).atDay(1);
		String suffix = month.format(PART_MONTH);
		String eventPart = "track_event_" + suffix;
		String dataPart = "track_event_data_" + suffix;
		createLeafPartitionIfAbsent("track_event", eventPart, monthStart, monthEnd, true);
		createLeafPartitionIfAbsent("track_event_data", dataPart, monthStart, monthEnd, false);
		// 时间线 (ts,id) 索引：PARTITION OF 时 PG 自动克隆父表索引并挂接（含 T3 的 ON ONLY 索引）；
		// 此处按 pg_inherits 校验，缺失则 CONCURRENTLY 补建并 ATTACH（新分区为空，代价可忽略；连接为自动提交）
		jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) conn -> {
			// 与 T4/后台补建共用 advisory 锁；取不到（补建进行中）就跳过校验——PG 已自动克隆，补建任务会再校验
			if (!TrackTimelineIndexes.tryLock(conn)) {
				log.info("时间线索引锁被占用，跳过新分区 {} 的索引校验（由后台补建任务兜底）", eventPart);
				return null;
			}
			try {
				TrackTimelineIndexes.ensurePartition(conn, eventPart, TrackTimelineIndexes.TIMELINE, true);
			} catch (java.sql.SQLException e) {
				log.warn("新分区 {} 时间线索引校验失败（由后台补建任务兜底）：{}", eventPart, e.getMessage());
			} finally {
				TrackTimelineIndexes.unlock(conn);
			}
			return null;
		});
	}

	/**
	 * 幂等创建单张月叶子分区。已存在则跳过；否则先撤离 default 中该月切片再 CREATE，
	 * 最后把撤离行写回父表（路由进新分区）。
	 */
	private void createLeafPartitionIfAbsent(String parentTable, String partName,
											LocalDate monthStart, LocalDate monthEnd, boolean fillfactor100) {
		Long exists = jdbc.queryForObject(
			"SELECT count(*) FROM pg_tables WHERE schemaname = current_schema() AND tablename = ?",
			Long.class, partName);
		if (exists != null && exists > 0) {
			return;
		}
		String defaultPart = parentTable + "_default";
		String from = monthStart.toString();
		String to = monthEnd.toString();
		jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) conn -> {
			boolean prev = conn.getAutoCommit();
			conn.setAutoCommit(false);
			try (java.sql.Statement st = conn.createStatement()) {
				// 与 CREATE 边界同一套 date 字面量，避免 timestamptz/会话时区切片不一致
				String evac = "_evac_" + partName;
				st.execute("CREATE TEMP TABLE \"" + evac + "\" ON COMMIT DROP AS"
					+ " SELECT * FROM \"" + defaultPart + "\""
					+ " WHERE received_at >= DATE '" + from + "' AND received_at < DATE '" + to + "'");
				int moved;
				try (java.sql.ResultSet rs = st.executeQuery("SELECT count(*) FROM \"" + evac + "\"")) {
					rs.next();
					moved = rs.getInt(1);
				}
				if (moved > 0) {
					st.execute("DELETE FROM \"" + defaultPart + "\""
						+ " WHERE received_at >= DATE '" + from + "' AND received_at < DATE '" + to + "'");
					log.info("月分区预建前从 {} 搬出 {} 行 → 即将创建 {}", defaultPart, moved, partName);
				}
				String create = "CREATE TABLE IF NOT EXISTS \"" + partName + "\" PARTITION OF " + parentTable
					+ " FOR VALUES FROM ('" + from + "') TO ('" + to + "')";
				if (fillfactor100) {
					create += " WITH (fillfactor = 100)";
				}
				st.execute(create);
				if (moved > 0) {
					st.execute("INSERT INTO " + parentTable + " SELECT * FROM \"" + evac + "\"");
				}
				conn.commit();
			} catch (Exception e) {
				conn.rollback();
				if (e instanceof RuntimeException re) {
					throw re;
				}
				throw new IllegalStateException("创建月分区失败：" + partName, e);
			} finally {
				conn.setAutoCommit(prev);
			}
			return null;
		});
	}

	/** 清理到期分区：月分区上界整体早于到期线（max retention_days）→ DETACH → DROP；返回清理个数 */
	private int dropExpiredPartitions() {
		Integer maxRetention = jdbc.queryForObject(
			"SELECT max(retention_days) FROM track_app WHERE is_deleted = 0", Integer.class);
		if (maxRetention == null || maxRetention < 1) {
			// 无应用：以系统默认保留期为到期线（防新库误清）
			maxRetention = TrackConstants.DEFAULT_RETENTION_DAYS;
		}
		LocalDate cutoff = LocalDate.now(ZoneOffset.UTC).minusDays(maxRetention);
		int dropped = 0;
		dropped += dropExpired("track_event", EVENT_PART_NAME, cutoff);
		dropped += dropExpired("track_event_data", EVENT_DATA_PART_NAME, cutoff);
		return dropped;
	}

	/** 单表到期分区清理：DETACH（摘出分区约束）后 DROP 为普通表（默认不归档） */
	private int dropExpired(String parentTable, Pattern namePattern, LocalDate cutoff) {
		List<String> partitions = jdbc.queryForList(
			"SELECT inhrelid::regclass::text FROM pg_inherits WHERE inhparent = ?::regclass", String.class, parentTable);
		int dropped = 0;
		for (String fullName : partitions) {
			String name = fullName.contains(".") ? fullName.substring(fullName.lastIndexOf('.') + 1) : fullName;
			Matcher matcher = namePattern.matcher(name);
			if (!matcher.matches()) {
				continue;
			}
			YearMonth month = YearMonth.of(Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)));
			// 月分区上界 = 次月 1 日；整体早于到期线才可删（含边界日不删：上界=到期线当日内仍可能有有效数据）
			LocalDate monthEnd = month.plusMonths(1).atDay(1);
			if (monthEnd.isAfter(cutoff)) {
				continue;
			}
			detachAndDrop(parentTable, name);
			log.info("到期分区已清理：{}（分区上界 {}，到期线 {}）", name, monthEnd, cutoff);
			dropped++;
		}
		// 孤儿表扫除：已 DETACH 但 DROP 没赶上（进程退出/上轮中断在两句之间）的月表还挂在库里，
		// 不再是父表分区、pg_inherits 列不到它，下一轮正常清理永远找不着——按命名模式 + 到期线直接 DROP
		dropped += dropOrphanTables(parentTable, namePattern, cutoff);
		return dropped;
	}

	/** DETACH 与 DROP 同一事务：中途失败整体回滚还挂在父表上，下轮重试；不再出现「已摘下又删不掉」的孤儿死角 */
	private void detachAndDrop(String parentTable, String name) {
		jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) conn -> {
			boolean prev = conn.getAutoCommit();
			conn.setAutoCommit(false);
			try (java.sql.Statement st = conn.createStatement()) {
				st.execute("ALTER TABLE " + parentTable + " DETACH PARTITION \"" + name + "\"");
				st.execute("DROP TABLE IF EXISTS \"" + name + "\"");
				conn.commit();
			} catch (Exception e) {
				conn.rollback();
				if (e instanceof RuntimeException re) {
					throw re;
				}
				throw new IllegalStateException("清理到期分区失败：" + name, e);
			} finally {
				conn.setAutoCommit(prev);
			}
			return null;
		});
	}

	/** 扫除已脱离父表、名字仍符合月分区规则且已到期的孤儿普通表 */
	private int dropOrphanTables(String parentTable, Pattern namePattern, LocalDate cutoff) {
		List<String> names = jdbc.queryForList(
			"SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace"
				+ " WHERE n.nspname = current_schema() AND c.relkind = 'r'"
				+ " AND c.oid NOT IN (SELECT inhrelid FROM pg_inherits)"
				+ " AND c.relname NOT IN (?, ?)", String.class, parentTable, parentTable + "_default");
		int dropped = 0;
		for (String name : names) {
			Matcher matcher = namePattern.matcher(name);
			if (!matcher.matches()) {
				continue;
			}
			YearMonth month = YearMonth.of(Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)));
			if (month.plusMonths(1).atDay(1).isAfter(cutoff)) {
				continue;
			}
			jdbc.execute("DROP TABLE IF EXISTS \"" + name + "\"");
			log.info("到期孤儿月表已清理：{}（已脱离父表残留）", name);
			dropped++;
		}
		return dropped;
	}

	/** 默认分区巡检：非空 = 预建失败或数据越界，告警 + 计数（整表不自动搬移；单月切片仅在 {@link #ensureMonthPartitions} 建区时撤离） */
	private void checkDefaultPartitions() {
		long eventRows = countRows("track_event_default");
		long dataRows = countRows("track_event_data_default");
		if (eventRows + dataRows > 0) {
			log.error("兜底默认分区存在残留数据：track_event_default {} 行，track_event_data_default {} 行"
				+ "（分区预建失败或 received_at 越界，请人工核查）", eventRows, dataRows);
			metrics.counter(TrackConstants.METRIC_DEFAULT_PARTITION_ROWS).increment(eventRows + dataRows);
		}
	}

	private long countRows(String table) {
		Long count = jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
		return count == null ? 0L : count;
	}
}
