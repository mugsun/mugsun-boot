package com.mugsun.boot.track.job;

import com.mugsun.boot.demo.ConditionalOnNotDemo;

import com.mugsun.boot.common.constant.TrackConstants;
import com.mugsun.boot.track.TrackDS;
import com.mugsun.boot.track.TrackReplayStorage;
import com.mugsun.boot.track.TrackReplayStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

/**
 * 回放保留期清理任务（G100）：按 {@code track_app.replay_retention_days} 逐应用到期线清理——
 * 删对象存储全部块 + 逻辑删元数据 + 复位 track_session.has_replay（防前端对已无数据的会话亮回放入口）。
 * <p><b>到期线</b>：start_time 早于 now − replay_retention_days；应用已删/缺省回退
 * {@value TrackConstants#REPLAY_DEFAULT_RETENTION_DAYS} 天（回放最高敏感，宁可早清不可滞留）。
 * <p>删除失败保留登记，留待下轮重试。
 * <p><b>节奏</b>：每小时 tick + 内存节流每日一轮（多节点各自节流 + 分布式锁兜底，同分区维护范式）；
 * 单轮内按 {@value TrackConstants#REPLAY_CLEAN_BATCH_SIZE} 行分批循环至清空（封顶 100 批防爆量）。
 */
@Component
@TrackDS
@ConditionalOnNotDemo
public class TrackReplayCleanJob {

	private static final Logger log = LoggerFactory.getLogger(TrackReplayCleanJob.class);

	/** 单轮分批上限（100 × 500 行 = 5 万/轮，正常量级远低于此；防异常积压下单轮失控） */
	private static final int MAX_BATCHES_PER_ROUND = 100;

	/** 到期回放查询：逐应用保留期（应用缺失回退默认）；storage_key 空（从未落储）的残行也一并捞出清理。
	 *  到期线取 Java 侧 UTC 墙钟绑定（与 TrackEventStore「TIMESTAMP=UTC 墙钟」写入规约同口径，不依赖库会话时区） */
	private static final String EXPIRED_QUERY = "SELECT r.id, r.session_id FROM track_replay r"
		+ " LEFT JOIN track_app a ON a.app_key = r.app_key AND a.is_deleted = 0"
		+ " WHERE r.is_deleted = 0 AND (r.cleaning = 1 OR"
		+ " r.start_time < ? - make_interval(days => coalesce(a.replay_retention_days, ?)))"
		+ " ORDER BY r.start_time LIMIT ?";

	/** 逻辑删元数据（读取以元数据为门，删即全站不可见） */
	private static final String MARK_DELETED = "UPDATE track_replay SET is_deleted = 1, update_time = now()"
		+ " WHERE id = ? AND is_deleted = 0";

	/** 复位会话回放标记（回放已清，会话不再亮回放入口） */
	private static final String RESET_SESSION_FLAG = "UPDATE track_session SET has_replay = 0, update_time = now()"
		+ " WHERE app_key = ? AND session_id = ? AND is_deleted = 0 AND has_replay = 1";

	private final JdbcTemplate jdbc;
	private final TransactionTemplate tx;
	private final TrackJobGuard guard;
	private final TrackReplayStorage storage;
	/** 上次清理日期（UTC；内存节流每日一轮，多节点各自节流 + 分布式锁兜底） */
	private volatile LocalDate lastCleanDay;

	public TrackReplayCleanJob(DataSource dataSource, TrackJobGuard guard, TrackReplayStorage storage) {
		this.jdbc = new JdbcTemplate(dataSource);
		this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
		this.guard = guard;
		this.storage = storage;
	}

	/** 每小时 tick：每日一轮清理（到期判定按行级保留期，幂等） */
	@Scheduled(fixedDelay = TrackConstants.REPLAY_CLEAN_TICK_MS)
	public void tick() {
		if (guard.isSchedulingDisabled()) {
			return;
		}
		LocalDate today = LocalDate.now(ZoneOffset.UTC);
		if (lastCleanDay != null && !today.isAfter(lastCleanDay)) {
			return;
		}
		cleanNow();
	}

	/** 供 PowerJob 处理器/集成测试手动触发：立即执行一轮（不经节流；带分布式锁），返回执行摘要 */
	public String cleanNow() {
		return guard.withLock(TrackConstants.LOCK_REPLAY_CLEAN, this::doClean, "未获调度锁（他节点执行中），跳过本轮");
	}

	/** 一轮清理（package-private 供测试直调）：分批循环至无到期行或触分批上限 */
	String doClean() {
		int cleaned = 0;
		int failedObjects = reclaimAbandoned();
		int batches = 0;
		while (batches < MAX_BATCHES_PER_ROUND) {
			List<Map<String, Object>> expired = jdbc.queryForList(EXPIRED_QUERY,
				LocalDateTime.now(ZoneOffset.UTC),
				TrackConstants.REPLAY_DEFAULT_RETENTION_DAYS, TrackConstants.REPLAY_CLEAN_BATCH_SIZE);
			if (expired.isEmpty()) {
				break;
			}
			batches++;
			int doneThisBatch = 0;
			for (Map<String, Object> row : expired) {
				int failed = cleanOne(row);
				failedObjects += Math.max(0, failed);
				if (failed == 0) {
					cleaned++;
					doneThisBatch++;
				}
			}
			if (doneThisBatch == 0) {
				// 整批都删不掉对象：元数据未标删、下轮再试；本轮不原地空转重扫同一批
				break;
			}
		}
		lastCleanDay = LocalDate.now(ZoneOffset.UTC);
		String summary = "回放保留期清理完成：清理 " + cleaned + " 个会话（对象删除失败 " + failedObjects + " 个）";
		if (cleaned > 0 || failedObjects > 0) {
			log.info(summary);
		}
		return summary;
	}

	private static final String SCOPE = " WHERE app_key = ? AND session_id = ? AND tenant_id = ?";
	private static final String BLOCK_COLUMNS = "app_key, session_id, tenant_id, segment_id, block_seq,"
		+ " storage_key, storage_platform, storage_base_path, block_state";

	/** 只在短事务中冻结。已提交的预留阻止清理，冻结后所有新预留都会被拒绝。 */
	private Frozen freeze(Map<String, Object> candidate) {
		return tx.execute(status -> {
			String sessionId = (String) candidate.get("session_id");
			TrackReplayStore.lockSession(jdbc, sessionId);
			List<Map<String, Object>> current = jdbc.queryForList("SELECT id, app_key, session_id, tenant_id,"
				+ " storage_key, storage_platform, storage_base_path, legacy_last_seq FROM track_replay"
				+ " WHERE id = ? AND is_deleted = 0 FOR UPDATE", candidate.get("id"));
			if (current.isEmpty()) {
				return null;
			}
			Map<String, Object> row = current.get(0);
			List<Map<String, Object>> blocks = jdbc.queryForList("SELECT " + BLOCK_COLUMNS
				+ " FROM track_replay_block" + SCOPE, row.get("app_key"), sessionId, row.get("tenant_id"));
			if (blocks.stream().anyMatch(b -> number(b, "block_state") != 1)) {
				return null;
			}
			jdbc.update("UPDATE track_replay SET cleaning = 1 WHERE id = ?", row.get("id"));
			return new Frozen(row, blocks);
		});
	}

	private record Frozen(Map<String, Object> row, List<Map<String, Object>> blocks) {
	}

	private static int number(Map<String, Object> row, String key) {
		return ((Number) row.get(key)).intValue();
	}

	/** 未发布的预留也可能已经上传。超过一天仍未提交时回收，跳过仍由上传事务锁住的行。 */
	int reclaimAbandoned() {
		List<Map<String, Object>> stale = jdbc.queryForList("WITH stale AS (SELECT app_key, session_id,"
			+ " segment_id, block_seq FROM track_replay_block WHERE block_state IN (0, 2)"
			+ " AND reserved_at < CURRENT_TIMESTAMP - INTERVAL '1 day' ORDER BY reserved_at LIMIT ?"
			+ " FOR UPDATE SKIP LOCKED) UPDATE track_replay_block b SET block_state = 2 FROM stale s"
			+ " WHERE (b.app_key,b.session_id,b.segment_id,b.block_seq) = (s.app_key,s.session_id,s.segment_id,s.block_seq)"
			+ " RETURNING b.*", TrackConstants.REPLAY_CLEAN_BATCH_SIZE);
		return removeBlocks(stale);
	}

	/** 每个确认成功的对象单独销登记。宕机落在两步之间时，下一轮按不存在处理。 */
	private int removeBlocks(List<Map<String, Object>> blocks) {
		int failed = 0;
		for (Map<String, Object> block : blocks) {
			int seq = number(block, "block_seq");
			String key = (String) block.get("storage_key");
			if (storage.deleteBlock((String) block.get("storage_platform"), (String) block.get("storage_base_path"),
				key)) {
				jdbc.update("DELETE FROM track_replay_block" + SCOPE
					+ " AND segment_id = ? AND block_seq = ? AND storage_key = ? AND block_state = ?",
					block.get("app_key"), block.get("session_id"), block.get("tenant_id"),
					block.get("segment_id"), seq, key, block.get("block_state"));
			} else {
				failed++;
			}
		}
		return failed;
	}

	int cleanOne(Map<String, Object> candidate) {
		Frozen frozen = freeze(candidate);
		if (frozen == null) {
			return -1;
		}
		Map<String, Object> row = frozen.row();
		int failed = removeBlocks(frozen.blocks());
		String key = (String) row.get("storage_key");
		// 旧协议从高往低推进上界。跳号按明确不存在处理，失败时保留尚未处理的前缀。
		for (int seq = number(row, "legacy_last_seq"); key != null && seq >= 0; seq--) {
			if (!storage.deleteBlock((String) row.get("storage_platform"), (String) row.get("storage_base_path"),
				key, seq)) {
				failed++;
				break;
			}
			jdbc.update("UPDATE track_replay SET legacy_last_seq = ? WHERE id = ? AND cleaning = 1"
				+ " AND legacy_last_seq = ?", seq - 1, row.get("id"), seq);
		}
		if (failed > 0) {
			return failed;
		}
		Boolean closed = tx.execute(status -> {
			Object app = row.get("app_key");
			Object session = row.get("session_id");
			if (jdbc.update(MARK_DELETED + " AND cleaning = 1 AND (legacy_last_seq < 0 OR storage_key IS NULL)"
				+ " AND NOT EXISTS (SELECT 1 FROM track_replay_block" + SCOPE + ")",
				row.get("id"), app, session, row.get("tenant_id")) != 1) {
				return false;
			}
			jdbc.update(RESET_SESSION_FLAG, app, session);
			return true;
		});
		return Boolean.TRUE.equals(closed) ? 0 : -1;
	}
}
