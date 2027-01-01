package com.mugsun.boot.track;

import cn.hutool.core.util.IdUtil;
import org.dromara.x.file.storage.core.FileInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;

/**
 * 回放元数据存储（PG 实现，{@code @TrackDS} 路由埋点独立库）：消费侧落库唯一出口。
 * <p>刻意用 JdbcTemplate 原生 SQL（同 {@link TrackEventStore} 理由）：消费线程跨租户混合、无会话上下文，
 * 原生 SQL 不经 MyBatis 拦截器，天然绕开租户行级插件（调用方 {@code TenantContext.ignore} 双保险，
 * 每行 tenant_id 显式自带）；upsert 语义写死在 SQL（累加/GREATEST/COALESCE 回填），乱序与重试安全。
 * <p><b>track_replay upsert 语义</b>（app_key + session_id 唯一，首块建行、后续块并入）：
 * start_time/storage_key/storage_platform/storage_base_path 取首块（冲突不覆盖）；
 * page_count/rrweb_events/size_bytes 累加；last_seq 取 GREATEST；
 * duration_ms 为墙钟口径（first_event_ts LEAST / last_event_ts GREATEST 归并后取极差，与播放器时间轴一致）；
 * distinct_id 空串回填、user_id/entry_path COALESCE 回填、has_error GREATEST 置位——
 * 回放块可能先于事件流会话落库（会话行尚无时身份/入口为空口径），后续块到达时从会话快照回填。
 * <p><b>track_session.has_replay</b>：GREATEST 置位不回退；会话行不存在时先落占位行
 * （start/end=首块到达时刻，首批事件替换占位时间）。
 */
@Component
@TrackDS
public class TrackReplayStore {

	private static final Logger log = LoggerFactory.getLogger(TrackReplayStore.class);
	private static final String BLOCK_SCOPE = " WHERE app_key = ? AND session_id = ? AND segment_id = ?"
		+ " AND block_seq = ? AND tenant_id = ?";
	private static final String REGISTER_BLOCK = "INSERT INTO track_replay_block"
		+ " (app_key, session_id, segment_id, block_seq, tenant_id, first_event_ts,"
		+ " storage_key, storage_platform, storage_base_path, content_sha256, claim_id)"
		+ " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
		+ " ON CONFLICT (app_key, session_id, segment_id, block_seq) DO UPDATE SET claim_id = EXCLUDED.claim_id"
		+ " WHERE track_replay_block.block_state = 0 AND track_replay_block.tenant_id = EXCLUDED.tenant_id"
		+ " AND track_replay_block.content_sha256 = EXCLUDED.content_sha256";

	/** 回放元数据 upsert：首块建行（start_time/存储坐标取首块），后续块累加 + 置位 + 空值回填；
	 * 时长为墙钟口径——first_event_ts 取 LEAST、last_event_ts 取 GREATEST，duration_ms = 末-首（与播放器时间轴一致） */
	private static final String REPLAY_UPSERT = "INSERT INTO track_replay (id, session_id, app_key, tenant_id,"
		+ " distinct_id, user_id, start_time, duration_ms, page_count, rrweb_events, size_bytes, has_error,"
		+ " entry_path, storage_key, last_seq, storage_platform, storage_base_path, first_event_ts, last_event_ts,"
		+ " create_time, update_time, is_deleted)"
		+ " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now(), now(), 0)"
		+ " ON CONFLICT (app_key, session_id) WHERE is_deleted = 0 DO UPDATE SET"
		+ " first_event_ts = LEAST(COALESCE(track_replay.first_event_ts, EXCLUDED.first_event_ts), EXCLUDED.first_event_ts),"
		+ " last_event_ts = GREATEST(COALESCE(track_replay.last_event_ts, EXCLUDED.last_event_ts), EXCLUDED.last_event_ts),"
		+ " duration_ms = LEAST(2147483647::numeric, GREATEST(0::numeric,"
		+ " GREATEST(COALESCE(track_replay.last_event_ts, EXCLUDED.last_event_ts), EXCLUDED.last_event_ts)::numeric"
		+ " - LEAST(COALESCE(track_replay.first_event_ts, EXCLUDED.first_event_ts), EXCLUDED.first_event_ts)::numeric"
		+ " ))::int,"
		+ " page_count = track_replay.page_count + EXCLUDED.page_count,"
		+ " rrweb_events = track_replay.rrweb_events + EXCLUDED.rrweb_events,"
		+ " size_bytes = track_replay.size_bytes + EXCLUDED.size_bytes,"
		+ " last_seq = GREATEST(track_replay.last_seq, EXCLUDED.last_seq),"
		+ " distinct_id = CASE WHEN track_replay.distinct_id = '' THEN EXCLUDED.distinct_id ELSE track_replay.distinct_id END,"
		+ " user_id = COALESCE(track_replay.user_id, EXCLUDED.user_id),"
		+ " entry_path = COALESCE(track_replay.entry_path, EXCLUDED.entry_path),"
		+ " has_error = GREATEST(track_replay.has_error, EXCLUDED.has_error),"
		+ " update_time = now() WHERE track_replay.tenant_id IS NOT DISTINCT FROM EXCLUDED.tenant_id";

	/** 会话回放置位：has_replay GREATEST(1) 不回退；会话行不存在落占位行（distinct_id 空串，事件流到达后自愈） */
	private static final String SESSION_MARK_REPLAY = "INSERT INTO track_session (id, session_id, app_key, tenant_id,"
		+ " distinct_id, start_time, end_time, has_replay, create_time, update_time, is_deleted)"
		+ " VALUES (?, ?, ?, ?, ?, ?, ?, 1, now(), now(), 0)"
		+ " ON CONFLICT (app_key, session_id) WHERE is_deleted = 0 DO UPDATE SET"
		+ " has_replay = GREATEST(track_session.has_replay, 1), update_time = now()"
		+ " WHERE track_session.tenant_id IS NOT DISTINCT FROM EXCLUDED.tenant_id";

	/** 会话快照查询（回放元数据的身份/入口/错误标记来源：事件流已裁定的服务端口径） */
	private static final String SESSION_SNAPSHOT = "SELECT distinct_id, user_id, tenant_id, entry_path, has_error"
		+ " FROM track_session WHERE session_id = ? AND app_key = ? AND is_deleted = 0";

	private final JdbcTemplate jdbc;
	private final TransactionTemplate tx;
	private final boolean demo;

	/** 注入全局路由数据源（连接获取时按 {@code @TrackDS} 压栈的 DataSourceKey 路由埋点库） */
	private final String registerBlockSql;
	private final String replayUpsertSql;
	private final String sessionMarkReplaySql;

	/** demo 下埋点账号只有 INSERT/SELECT，upsert 降级为 DO NOTHING（见 TrackInsertOnlySql） */
	public TrackReplayStore(DataSource dataSource,
			@org.springframework.beans.factory.annotation.Value("${mugsun.demo.enabled:false}") boolean demo) {
		this.jdbc = new JdbcTemplate(dataSource);
		this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
		this.demo = demo;
		this.registerBlockSql = TrackInsertOnlySql.pick(REGISTER_BLOCK, demo);
		this.replayUpsertSql = TrackInsertOnlySql.pick(REPLAY_UPSERT, demo);
		this.sessionMarkReplaySql = TrackInsertOnlySql.pick(SESSION_MARK_REPLAY, demo);
	}

	/** 会话快照（distinctId/userId/tenantId/entryPath/hasError；会话行不存在返回 null 由各调用方兜底） */
	public SessionSnapshot snapshotOfSession(String sessionId, String appKey) {
		List<SessionSnapshot> rows = jdbc.query(SESSION_SNAPSHOT, (rs, i) -> new SessionSnapshot(
			rs.getString("distinct_id"),
			rs.getObject("user_id") == null ? null : rs.getLong("user_id"),
			rs.getString("tenant_id"),
			rs.getString("entry_path"),
			rs.getInt("has_error")), sessionId, appKey);
		return rows.isEmpty() ? null : rows.get(0);
	}

	/** 清理和预留共用同一把 PG 事务锁。首块可能还没有可供 FOR UPDATE 的汇总行。 */
	public static void lockSession(JdbcTemplate jdbc, String sessionId) {
		jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> {
			// 锁由事务结束自动释放。
		}, sessionId);
	}

	/**
	 * 三段式 Claim-Check 落盘，严禁在任何数据库事务或行锁内执行对象存储网络 I/O：
	 * <ol>
	 *   <li>Tx1 短事务：锁会话校验 app_key/租户/未冻结/不盖旧范围 → 插 {@code block_state=0} 预留不可变 UUID 对象键 → 读取预留坐标并立刻提交；</li>
	 *   <li>无事务、无行锁：按已提交预留坐标执行 {@code storage.save()} 上传对象；</li>
	 *   <li>Tx2 短事务：锁单块行校验 {@code block_state=0} 与 {@code content_sha256} → upsert 会话与汇总 → CAS 置 {@code block_state=1} 并提交。</li>
	 * </ol>
	 */
	public boolean persistBlock(TrackReplayBlock block, TrackReplayStorage storage, SessionSnapshot snapshot) {
		String tenantId = snapshot != null && snapshot.tenantId() != null && !snapshot.tenantId().isBlank()
			? snapshot.tenantId() : block.getTenantId();
		block.setTenantId(tenantId);
		if (block.claimId == 0) {
			block.claimId = IdUtil.getSnowflakeNextId();
		}
		String digest = contentDigest(block.getGzBytes());
		FileInfo planned = storage.plan(block);
		String base = planned.getBasePath() == null ? "" : planned.getBasePath();
		String key = planned.getUrl() != null ? planned.getUrl() : base + planned.getPath() + planned.getFilename();
		if (key.length() > 512 || base.length() > 255 || planned.getPlatform().length() > 64) {
			throw new IllegalArgumentException("回放预留对象坐标超长");
		}
		Object[] pk = {block.getAppKey(), block.getSessionId(), block.getSegmentId(), block.getSeq(), tenantId};

		Reservation reserved = tx.execute(status -> {
			lockSession(jdbc, block.getSessionId());
			List<Boolean> forbidden = jdbc.query("SELECT app_key, tenant_id, cleaning, legacy_last_seq"
				+ " FROM track_replay WHERE session_id = ? AND app_key = ? AND (is_deleted = 0 OR cleaning = 1)",
				(rs, n) -> rs.getInt("cleaning") == 1 || !block.getAppKey().equals(rs.getString("app_key"))
					|| !tenantId.equals(rs.getString("tenant_id"))
					|| (block.getSegmentId().isEmpty() && block.getSeq() <= rs.getInt("legacy_last_seq")),
				block.getSessionId(), block.getAppKey());
			if (forbidden.contains(true)) {
				return null;
			}
			jdbc.update(registerBlockSql, block.getAppKey(), block.getSessionId(), block.getSegmentId(),
				block.getSeq(), tenantId, block.getFirstEventTs(), key, planned.getPlatform(), base, digest, block.claimId);
			List<Reservation> rows = jdbc.query("SELECT block_state, content_sha256, storage_key, storage_platform,"
				+ " storage_base_path, claim_id FROM track_replay_block" + BLOCK_SCOPE,
				(rs, n) -> new Reservation(rs.getInt("block_state"), rs.getString("content_sha256"),
					rs.getString("storage_key"), rs.getString("storage_platform"), rs.getString("storage_base_path"), rs.getLong("claim_id")), pk);
			if (rows.isEmpty()) {
				return null;
			}
			Reservation row = rows.get(0);
			if (!sameDigest(digest, row.digest())) {
				log.warn("回放分片内容与原登记不符，拒绝覆盖");
				return null;
			}
			// 发布提交后若连接中断，原任务重试能认出自己的回执，其他重复请求不再记账。
			return row.claimId() == block.claimId && (row.state() == 0 || row.state() == 1) ? row : null;
		});
		if (reserved == null) {
			return false;
		}
		if (reserved.state() == 1) {
			return reserved.key().equals(block.pendingStorageKey);
		}
		block.pendingStorageKey = reserved.key();

		// 事务外、无行锁上传不可变对象键：避免对象存储慢响应拖垮数据库连接池。
		FileInfo original = TrackReplayStorage.toFileInfo(reserved.platform(), reserved.base(), reserved.key());
		storage.save(block, original);

		return Boolean.TRUE.equals(tx.execute(status -> {
			List<Reservation> rows = jdbc.query("SELECT block_state, content_sha256, storage_key, storage_platform,"
				+ " storage_base_path, claim_id FROM track_replay_block" + BLOCK_SCOPE + " FOR UPDATE",
				(rs, n) -> new Reservation(rs.getInt("block_state"), rs.getString("content_sha256"),
					rs.getString("storage_key"), rs.getString("storage_platform"), rs.getString("storage_base_path"), rs.getLong("claim_id")), pk);
			if (rows.isEmpty()) {
				return false;
			}
			Reservation row = rows.get(0);
			if (!sameDigest(digest, row.digest())) {
				log.warn("回放分片内容与原登记不符，拒绝覆盖");
				return false;
			}
			if (row.state() != 0 || row.claimId() != block.claimId || !reserved.key().equals(row.key())) {
				return false;
			}
			FileInfo committed = TrackReplayStorage.toFileInfo(row.platform(), row.base(), row.key());
			updateSessionAndReplay(block, committed, snapshot, tenantId, row.key());
			if (jdbc.update("UPDATE track_replay_block SET block_state = 1" + BLOCK_SCOPE + " AND block_state = 0", pk) != 1) {
				throw new IllegalStateException("回放分片预留已失效");
			}
			return true;
		}));
	}

	/** 先用原对象键冻结本次预留。仅在事务外确认对象已清除后销账，失败由清理任务续做。 */
	public void abandon(TrackReplayBlock block, TrackReplayStorage storage) {
		String key = block.pendingStorageKey;
		if (key == null) {
			return;
		}
		Object[] args = { block.getAppKey(), block.getSessionId(), block.getSegmentId(), block.getSeq(),
			block.getTenantId(), key, contentDigest(block.getGzBytes()), block.claimId };
		String scope = BLOCK_SCOPE + " AND storage_key = ? AND content_sha256 = ? AND claim_id = ?";
		var rows = jdbc.query("UPDATE track_replay_block SET block_state = 2" + scope
			+ " AND block_state = 0 RETURNING storage_platform, storage_base_path",
			(rs, i) -> TrackReplayStorage.toFileInfo(rs.getString(1), rs.getString(2), key), args);
		for (var row : rows) {
			if (storage.deleteBlock(row.getPlatform(), row.getBasePath(), key)) {
				jdbc.update("DELETE FROM track_replay_block" + scope + " AND block_state = 2", args);
			}
		}
	}

	private record Reservation(int state, String digest, String key, String platform, String base, long claimId) {
	}

	private static boolean sameDigest(String a, String b) {
		return a != null && b != null
			&& MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
	}

	private static String contentDigest(byte[] bytes) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	private void updateSessionAndReplay(TrackReplayBlock block, FileInfo stored, SessionSnapshot snapshot,
									   String tenantId, String key) {
		LocalDateTime receivedAt = localTs(block.getReceivedAtMs());
		String distinctId = snapshot != null && snapshot.distinctId() != null ? snapshot.distinctId() : "";
		Long userId = snapshot == null ? null : snapshot.userId();
		String entryPath = snapshot == null ? null : snapshot.entryPath();
		int hasError = snapshot == null ? 0 : snapshot.hasError();

		int marked = jdbc.update(sessionMarkReplaySql, IdUtil.getSnowflakeNextId(), block.getSessionId(), block.getAppKey(),
			tenantId, distinctId, receivedAt, receivedAt);

		int merged = jdbc.update(replayUpsertSql, ps -> {
			ps.setLong(1, IdUtil.getSnowflakeNextId());
			ps.setString(2, block.getSessionId());
			ps.setString(3, block.getAppKey());
			ps.setString(4, tenantId);
			ps.setString(5, distinctId);
			if (userId == null) {
				ps.setNull(6, Types.BIGINT);
			} else {
				ps.setLong(6, userId);
			}
			ps.setTimestamp(7, Timestamp.valueOf(receivedAt));
			// duration_ms 墙钟口径 = 末事件-首事件（INT 列钳制防溢出）；冲突侧由 SQL 按 LEAST/GREATEST 重算
			ps.setInt(8, (int) Math.min(Math.max(0, block.getLastEventTs() - block.getFirstEventTs()),
				Integer.MAX_VALUE));
			ps.setInt(9, block.getPageCount());
			ps.setInt(10, block.getRrwebEvents());
			// 体积展示口径 = 压缩后真实字节（对象存储占用；累计上限控制走解压后口径，见摄入服务）
			ps.setLong(11, block.getGzBytes().length);
			ps.setInt(12, hasError);
			ps.setString(13, entryPath);
			ps.setString(14, key);
			ps.setInt(15, block.getSeq());
			ps.setString(16, stored.getPlatform());
			ps.setString(17, stored.getBasePath());
			ps.setLong(18, block.getFirstEventTs());
			ps.setLong(19, block.getLastEventTs());
		});
		// 同应用下也要保持会话的租户归属。
		if (!demo && (marked != 1 || merged != 1)) {
			throw new IllegalStateException("回放会话与应用不匹配");
		}
	}

	/** 会话快照（track_session 行投影；身份/租户均事件流服务端裁定口径） */
	public record SessionSnapshot(String distinctId, Long userId, String tenantId, String entryPath, int hasError) {
	}

	/** epoch 毫秒 → UTC 墙钟（TIMESTAMP 列绑定规约，与 TrackEventStore 同口径） */
	private static LocalDateTime localTs(long epochMs) {
		return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneOffset.UTC);
	}
}
