package com.mugsun.boot.track;

import cn.hutool.core.util.IdUtil;
import com.mugsun.boot.cache.ReplicaInvalidations;
import org.springframework.beans.factory.annotation.Autowired;
import com.mugsun.boot.common.constant.TrackConstants;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 埋点事件存储（PG 实现，{@code @TrackDS} 路由埋点独立库）：消费侧批量落库的唯一出口。
 * <p>刻意用 JdbcTemplate 原生批量 SQL 而非 MyBatis-Flex mapper：
 * ① 分区表批量 INSERT 需显式 {@code ON CONFLICT (app_key, event_id, received_at) DO NOTHING} 同接收窗兜底；
 * ② 消费批跨租户混合，原生 SQL 不经 MyBatis 拦截器，天然绕开租户行级插件对混合批写的条件改写
 * （配合调用方 {@code TenantContext.ignore} 双保险，每行 tenant_id 显式自带）；
 * ③ 会话 upsert 写死 LEAST/GREATEST/CASE WHEN/累加/置位语义（乱序安全，绝不用裸 EXCLUDED 覆盖）。
 * <p>时间绑定规约：TIMESTAMPTZ 列一律 {@link OffsetDateTime}（UTC）；应用绑定的 TIMESTAMP 列一律 UTC 墙钟
 * {@link LocalDateTime}，同一列只有一种口径，会话时长差值计算无时区漂移。
 * <p>库内 now() 写进 TIMESTAMP 列的是连接时区（即 JVM 默认时区，镜像默认 Asia/Shanghai）的钟点，不是 UTC 墙钟：
 * 只用于 create_time / update_time、track_identity 的 first_bind_time / last_seen_time、
 * track_event_def 的 first_seen_time / last_seen_time。读这些列要按 JVM 默认时区换算，也不要拿它们和 UTC 墙钟列比较。
 */
@Component
@TrackDS
public class TrackEventStore {

	/**
	 * 会话增量聚合（消费侧批内同 session 先聚合的参数对象）：
	 * startTime/endTime 取批内校时后 ts 极值，entryPath 取最早事件的路径，exitPath 取最近的非空路径，
	 * pageviews/eventCount 为批内计数（落库累加），hasError/settled 为批内置位（落库 GREATEST 不回退）。
	 */
	public record SessionAggregate(String sessionId, String appKey, String tenantId, String distinctId, Long userId,
								   LocalDateTime startTime, LocalDateTime endTime, int durationMs,
								   int pageviews, int eventCount, String entryPath, String exitPath,
								   String referrerDomain, String utmSource, String browser, String os, String device,
								   String ipRegion, int hasError, int settled) {
	}

	/** $identify 待绑定（已过 token 一致性核对）：首绑语义——冲突只刷 last_seen_time，user_id 绝不覆盖 */
	public record IdentityBinding(String appKey, String distinctId, Long userId, String tenantId) {
	}

	/** 未见事件名自动注册（first/last_seen） */
	public record EventDefSeen(String appKey, String eventName, String tenantId) {
	}

	private record SessionKey(String appKey, String sessionId) {}
	private record IdentityKey(String appKey, String distinctId) {}
	private record EventDefKey(String appKey, String eventName) {}

	/** 事件批量 INSERT（ON CONFLICT 同接收窗兜底） */
	private static final String EVENT_INSERT = "INSERT INTO track_event (id, event_id, app_key, event_name,"
		+ " client_ts, ts, received_at, clock_skewed, distinct_id, user_id, session_id, tenant_id,"
		+ " url_path, route_path, page_title, referrer_domain, utm_source, utm_medium, utm_campaign,"
		+ " browser, os, device, ip, ip_region, duration_ms, error_fingerprint, geo_lon, geo_lat, props)"
		+ " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)"
		+ " ON CONFLICT (app_key, event_id, received_at) DO NOTHING";

	/** 会话增量 upsert：乱序安全语义写死（LEAST/GREATEST/CASE WHEN/累加/置位不回退） */
	static final String SESSION_UPSERT = "INSERT INTO track_session (id, session_id, app_key, tenant_id,"
		+ " distinct_id, user_id, start_time, end_time, duration_ms, pageviews, event_count, is_bounce,"
		+ " entry_path, exit_path, referrer_domain, utm_source, browser, os, device, ip_region,"
		+ " has_error, has_replay, settled, create_time, update_time, is_deleted)"
		+ " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, now(), now(), 0)"
		+ " ON CONFLICT (app_key, session_id) WHERE is_deleted = 0 DO UPDATE SET"
		+ " distinct_id = CASE WHEN track_session.distinct_id = '' THEN EXCLUDED.distinct_id ELSE track_session.distinct_id END,"
		// 回放占位行的时间来自上传请求，不能影响真实会话的起止、时长和结算状态。
		+ " start_time = CASE WHEN track_session.event_count = 0 THEN EXCLUDED.start_time"
		+ " ELSE LEAST(track_session.start_time, EXCLUDED.start_time) END,"
		+ " end_time = CASE WHEN track_session.event_count = 0 THEN EXCLUDED.end_time"
		+ " ELSE GREATEST(track_session.end_time, EXCLUDED.end_time) END,"
		+ " duration_ms = CASE WHEN track_session.event_count = 0 THEN EXCLUDED.duration_ms"
		+ " ELSE LEAST(GREATEST(EXTRACT(EPOCH FROM (GREATEST(track_session.end_time, EXCLUDED.end_time)"
		+ " - LEAST(track_session.start_time, EXCLUDED.start_time))) * 1000, 0), 2147483647)::INT END,"
		+ " entry_path = CASE WHEN track_session.event_count = 0 THEN EXCLUDED.entry_path"
		+ " WHEN EXCLUDED.entry_path IS NOT NULL AND (NULLIF(track_session.entry_path, '') IS NULL"
		+ " OR EXCLUDED.start_time < track_session.start_time) THEN EXCLUDED.entry_path ELSE track_session.entry_path END,"
		+ " exit_path = CASE WHEN track_session.event_count = 0 THEN EXCLUDED.exit_path"
		+ " WHEN EXCLUDED.exit_path IS NOT NULL AND EXCLUDED.end_time >= track_session.end_time"
		+ " THEN EXCLUDED.exit_path ELSE track_session.exit_path END,"
		// 会话来源规则（referrer_domain / utm_source）：跟随会话最早的事件，与 entry_path 同口径。
		// - 本批起点更早（入口事件晚到，如离线补发、多标签并发、重试）且带来源 → 覆盖为本批的来源；
		// - 否则只在库里为空时回填（首批恰好没来源，后到的批有）；已有来源不被更晚的事件改写。
		// 例外：入口事件晚到但自身没来源（直接访问）时，保留已有来源，不会清空——来源宁可多记、不丢。
		+ " referrer_domain = CASE WHEN EXCLUDED.referrer_domain IS NOT NULL AND EXCLUDED.start_time < track_session.start_time"
		+ " THEN EXCLUDED.referrer_domain ELSE COALESCE(track_session.referrer_domain, EXCLUDED.referrer_domain) END,"
		+ " utm_source = CASE WHEN EXCLUDED.utm_source IS NOT NULL AND EXCLUDED.start_time < track_session.start_time"
		+ " THEN EXCLUDED.utm_source ELSE COALESCE(track_session.utm_source, EXCLUDED.utm_source) END,"
		+ " pageviews = track_session.pageviews + EXCLUDED.pageviews,"
		+ " event_count = track_session.event_count + EXCLUDED.event_count,"
		+ " has_error = GREATEST(track_session.has_error, EXCLUDED.has_error),"
		+ " settled = CASE WHEN track_session.event_count = 0 THEN EXCLUDED.settled"
		+ " ELSE GREATEST(track_session.settled, EXCLUDED.settled) END,"
		+ " is_bounce = CASE WHEN track_session.event_count = 0 THEN EXCLUDED.is_bounce ELSE track_session.is_bounce END,"
		+ " browser = COALESCE(track_session.browser, EXCLUDED.browser),"
		+ " os = COALESCE(track_session.os, EXCLUDED.os),"
		+ " device = COALESCE(track_session.device, EXCLUDED.device),"
		+ " ip_region = COALESCE(track_session.ip_region, EXCLUDED.ip_region),"
		+ " user_id = COALESCE(track_session.user_id, EXCLUDED.user_id),"
		+ " update_time = now() WHERE track_session.tenant_id IS NOT DISTINCT FROM EXCLUDED.tenant_id";

	/** identity upsert：user_id 首绑写入后绝不覆盖（共享设备防串号），冲突只刷 last_seen_time */
	private static final String IDENTITY_UPSERT = "INSERT INTO track_identity (id, app_key, distinct_id, user_id,"
		+ " tenant_id, first_bind_time, last_seen_time, create_time, update_time, is_deleted)"
		+ " VALUES (?, ?, ?, ?, ?, now(), now(), now(), now(), 0)"
		+ " ON CONFLICT (app_key, distinct_id) WHERE is_deleted = 0 DO UPDATE SET"
		+ " last_seen_time = now(), update_time = now()";

	/** 事件定义自动注册：未见事件名 upsert（first_seen/last_seen），冲突只刷 last_seen_time */
	private static final String EVENT_DEF_UPSERT = "INSERT INTO track_event_def (id, app_key, event_name, status,"
		+ " first_seen_time, last_seen_time, tenant_id, create_time, update_time, is_deleted)"
		+ " VALUES (?, ?, ?, 1, now(), now(), ?, now(), now(), 0)"
		+ " ON CONFLICT (app_key, event_name) WHERE is_deleted = 0 DO UPDATE SET"
		+ " last_seen_time = now(), update_time = now()";

	private final JdbcTemplate jdbc;

	/** 注入全局路由数据源（FlexDataSource）：连接获取时按 {@code @TrackDS} 压栈的 DataSourceKey 路由埋点库 */
	private final String sessionUpsertSql;
	private final String identityUpsertSql;
	private final String eventDefUpsertSql;

	/** demo 下埋点账号只有 INSERT/SELECT，upsert 降级为 DO NOTHING（见 TrackInsertOnlySql） */
	/** 事件 + 会话/身份/事件定义四写一个事务的模板（绑的是路由数据源本身，@TrackDS 压栈后取连接即埋点库） */
	private final org.springframework.transaction.support.TransactionTemplate txTemplate;

	private final ReplicaInvalidations invalidations;

	TrackEventStore(DataSource dataSource, boolean demo) {
		this(dataSource, ReplicaInvalidations.local(), demo);
	}

	@Autowired
	public TrackEventStore(DataSource dataSource, ReplicaInvalidations invalidations,
			@org.springframework.beans.factory.annotation.Value("${mugsun.demo.enabled:false}") boolean demo) {
		this.invalidations = invalidations;
		this.jdbc = new JdbcTemplate(dataSource);
		this.txTemplate = new org.springframework.transaction.support.TransactionTemplate(
			new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource));
		this.sessionUpsertSql = TrackInsertOnlySql.pick(SESSION_UPSERT, demo);
		this.identityUpsertSql = TrackInsertOnlySql.pick(IDENTITY_UPSERT, demo);
		this.eventDefUpsertSql = TrackInsertOnlySql.pick(EVENT_DEF_UPSERT, demo);
	}

	/** 跨接收窗去重：事件表唯一键带 received_at（分区键），同 event_id 不同接收时刻能插两行——Redis 幂等故障放行时就靠这张不带接收时间的去重表兜底 */
	private static final String DEDUP_INSERT = "INSERT INTO track_event_dedup"
		+ " (id, app_key, event_id, tenant_id, received_at, create_time, update_time, is_deleted)"
		+ " VALUES (?, ?, ?, ?, ?, now(), now(), 0)"
		+ " ON CONFLICT (app_key, event_id) WHERE is_deleted = 0 DO NOTHING";

	/**
	 * 一批落库一个事务：先去重登记（同 event_id 已落过的整条剔除）→ 事件插入 → 会话/身份/事件定义 upsert。
	 * 同事务保证中途失败整体回滚（含去重登记），重试时不会重复累加会话计数，也不会在 Redis 幂等降级时重复入库。
	 * 返回真正新落库的事件（去重剔除后的），会话聚合只按新事件算。
	 */
	public List<TrackIngestEvent> persistAll(List<TrackIngestEvent> events) {
		if (events.isEmpty()) {
			return List.of();
		}
		return txTemplate.execute(status -> {
			var marked = insertReturning(DEDUP_INSERT, events, 5, (ps, offset, e) -> {
				ps.setString(offset + 2, e.getAppKey());
				ps.setString(offset + 3, e.getEventId());
				ps.setString(offset + 4, e.getTenantId());
				ps.setObject(offset + 5, offsetTs(e.getReceivedAtMs()));
			});
			var fresh = insertEvents(marked);
			if (fresh.isEmpty()) {
				return fresh;
			}
			upsertSessions(aggregateSessions(fresh));
			upsertIdentities(bindingsOf(fresh));
			upsertEventDefs(eventDefsOf(fresh));
			return fresh;
		});
	}

	/** 批内同 session 聚合（appKey+sessionId 分组；极值/计数/置位口径与会话 upsert 语义咬合。原在消费侧，迁来与去重同一事务） */
	static List<SessionAggregate> aggregateSessions(List<TrackIngestEvent> batch) {
		Map<SessionKey, List<TrackIngestEvent>> bySession = new LinkedHashMap<>();
		for (TrackIngestEvent e : batch) {
			bySession.computeIfAbsent(new SessionKey(e.getAppKey(), e.getSessionId()), k -> new ArrayList<>()).add(e);
		}
		List<SessionAggregate> out = new ArrayList<>(bySession.size());
		for (List<TrackIngestEvent> group : bySession.values()) {
			TrackIngestEvent earliest = null;
			long maxTs = Long.MIN_VALUE;
			TrackIngestEvent exit = null;
			int pageviews = 0;
			int hasError = 0;
			int settled = 0;
			Long userId = null;
			for (TrackIngestEvent e : group) {
				if (earliest == null || e.getTsMs() < earliest.getTsMs()) {
					earliest = e;
				}
				maxTs = Math.max(maxTs, e.getTsMs());
				// 无路径的事件仍推进结束时间。同毫秒保留最后到达的非空出口。
				if (sessionPath(e) != null && (exit == null || e.getTsMs() >= exit.getTsMs())) {
					exit = e;
				}
				if (com.mugsun.boot.common.constant.TrackConstants.EVENT_PAGEVIEW.equals(e.getEventName())) {
					pageviews++;
				}
				if (com.mugsun.boot.common.constant.TrackConstants.EVENT_ERROR.equals(e.getEventName())) {
					hasError = 1;
				}
				if (com.mugsun.boot.common.constant.TrackConstants.EVENT_SESSION_END.equals(e.getEventName())) {
					settled = 1;
				}
				if (userId == null && e.getUserId() != null) {
					userId = e.getUserId();
				}
			}
			TrackIngestEvent first = group.get(0);
			long duration = maxTs - earliest.getTsMs();
			out.add(new SessionAggregate(
				first.getSessionId(), first.getAppKey(), first.getTenantId(), first.getDistinctId(), userId,
				localTs(earliest.getTsMs()), localTs(maxTs),
				(int) Math.min(duration, Integer.MAX_VALUE), pageviews, group.size(),
				sessionPath(earliest), exit == null ? null : exit.getUrlPath(),
				earliest.getReferrerDomain(), earliest.getUtmSource(), earliest.getBrowser(), earliest.getOs(),
				earliest.getDevice(), earliest.getIpRegion(), hasError, settled));
		}
		return out;
	}

	/** 空白路径统一绑定为 SQL NULL，避免跨批更新时覆盖已有路径。 */
	private static String sessionPath(TrackIngestEvent event) {
		String path = event.getUrlPath();
		return path == null || path.isBlank() ? null : path;
	}

	static List<IdentityBinding> bindingsOf(List<TrackIngestEvent> batch) {
		Map<IdentityKey, IdentityBinding> bindings = new LinkedHashMap<>();
		for (TrackIngestEvent e : batch) {
			if (e.getIdentifyUserId() == null) {
				continue;
			}
			bindings.putIfAbsent(new IdentityKey(e.getAppKey(), e.getDistinctId()),
				new IdentityBinding(e.getAppKey(), e.getDistinctId(), e.getIdentifyUserId(), e.getTenantId()));
		}
		return new ArrayList<>(bindings.values());
	}

	static List<EventDefSeen> eventDefsOf(List<TrackIngestEvent> batch) {
		Map<EventDefKey, EventDefSeen> defs = new LinkedHashMap<>();
		for (TrackIngestEvent e : batch) {
			defs.putIfAbsent(new EventDefKey(e.getAppKey(), e.getEventName()),
				new EventDefSeen(e.getAppKey(), e.getEventName(), e.getTenantId()));
		}
		return new ArrayList<>(defs.values());
	}

	private static java.time.LocalDateTime localTs(long epochMs) {
		return java.time.LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(epochMs), java.time.ZoneOffset.UTC);
	}

	@FunctionalInterface
	private interface RowBinder<T> {
		void bind(PreparedStatement ps, int offset, T row) throws SQLException;
	}

	/**
	 * 每行分配独立 id，用 RETURNING 回传的主键筛选真实插入行并保留输入顺序。
	 * 分块限制绑定参数数量，避免依赖 JDBC 重写批次后不确定的更新计数。
	 */
	private <T> List<T> insertReturning(String sql, List<T> rows, int width, RowBinder<T> binder) {
		int start = sql.indexOf(" VALUES ") + " VALUES ".length();
		int end = sql.indexOf(" ON CONFLICT ");
		String tuple = sql.substring(start, end);
		List<T> inserted = new ArrayList<>(rows.size());
		for (int from = 0; from < rows.size(); from += TrackConstants.CONSUME_BATCH_SIZE) {
			var chunk = rows.subList(from, Math.min(from + TrackConstants.CONSUME_BATCH_SIZE, rows.size()));
			String statement = sql.substring(0, start) + String.join(", ", java.util.Collections.nCopies(chunk.size(), tuple))
				+ sql.substring(end) + " RETURNING id";
			long[] ids = new long[chunk.size()];
			var returned = new java.util.HashSet<>(jdbc.query(statement, ps -> {
				for (int i = 0; i < chunk.size(); i++) {
					ids[i] = IdUtil.getSnowflakeNextId();
					ps.setLong(i * width + 1, ids[i]);
					binder.bind(ps, i * width, chunk.get(i));
				}
			}, (rs, n) -> rs.getLong(1)));
			for (int i = 0; i < ids.length; i++) {
				if (returned.contains(ids[i])) {
					inserted.add(chunk.get(i));
				}
			}
		}
		return inserted;
	}

	public List<TrackIngestEvent> insertEvents(List<TrackIngestEvent> events) {
		return insertReturning(EVENT_INSERT, events, 29, (ps, offset, e) -> {
			ps.setString(offset + 2, e.getEventId());
			ps.setString(offset + 3, e.getAppKey());
			ps.setString(offset + 4, e.getEventName());
			ps.setObject(offset + 5, offsetTs(e.getClientTsMs()));
			ps.setObject(offset + 6, offsetTs(e.getTsMs()));
			ps.setObject(offset + 7, offsetTs(e.getReceivedAtMs()));
			ps.setInt(offset + 8, e.getClockSkewed());
			ps.setString(offset + 9, e.getDistinctId());
			if (e.getUserId() == null) {
				ps.setNull(offset + 10, Types.BIGINT);
			} else {
				ps.setLong(offset + 10, e.getUserId());
			}
			ps.setString(offset + 11, e.getSessionId());
			ps.setString(offset + 12, e.getTenantId());
			ps.setString(offset + 13, e.getUrlPath());
			ps.setString(offset + 14, e.getRoutePath());
			ps.setString(offset + 15, e.getPageTitle());
			ps.setString(offset + 16, e.getReferrerDomain());
			ps.setString(offset + 17, e.getUtmSource());
			ps.setString(offset + 18, e.getUtmMedium());
			ps.setString(offset + 19, e.getUtmCampaign());
			ps.setString(offset + 20, e.getBrowser());
			ps.setString(offset + 21, e.getOs());
			ps.setString(offset + 22, e.getDevice());
			ps.setString(offset + 23, e.getIp());
			ps.setString(offset + 24, e.getIpRegion());
			if (e.getDurationMs() == null) {
				ps.setNull(offset + 25, Types.INTEGER);
			} else {
				ps.setInt(offset + 25, e.getDurationMs());
			}
			ps.setString(offset + 26, e.getErrorFingerprint());
			if (e.getGeoLon() == null) {
				ps.setNull(offset + 27, Types.NUMERIC);
			} else {
				ps.setDouble(offset + 27, e.getGeoLon());
			}
			if (e.getGeoLat() == null) {
				ps.setNull(offset + 28, Types.NUMERIC);
			} else {
				ps.setDouble(offset + 28, e.getGeoLat());
			}
			// jsonb 列：Types.OTHER 传 JSON 文本（PG 驱动按 jsonb 绑定）
			ps.setObject(offset + 29, e.getPropsJson() == null ? "{}" : e.getPropsJson(), Types.OTHER);
		});
	}

	/** 会话增量 upsert（批内已按 session 聚合；SQL 写死乱序安全语义） */
	public void upsertSessions(List<SessionAggregate> sessions) {
		jdbc.batchUpdate(sessionUpsertSql, new BatchPreparedStatementSetter() {
			@Override
			public void setValues(PreparedStatement ps, int i) throws SQLException {
				SessionAggregate s = sessions.get(i);
				ps.setLong(1, IdUtil.getSnowflakeNextId());
				ps.setString(2, s.sessionId());
				ps.setString(3, s.appKey());
				ps.setString(4, s.tenantId());
				ps.setString(5, s.distinctId());
				if (s.userId() == null) {
					ps.setNull(6, Types.BIGINT);
				} else {
					ps.setLong(6, s.userId());
				}
				ps.setObject(7, s.startTime());
				ps.setObject(8, s.endTime());
				ps.setInt(9, s.durationMs());
				ps.setInt(10, s.pageviews());
				ps.setInt(11, s.eventCount());
				ps.setString(12, s.entryPath());
				ps.setString(13, s.exitPath());
				ps.setString(14, s.referrerDomain());
				ps.setString(15, s.utmSource());
				ps.setString(16, s.browser());
				ps.setString(17, s.os());
				ps.setString(18, s.device());
				ps.setString(19, s.ipRegion());
				ps.setInt(20, s.hasError());
				ps.setInt(21, s.settled());
			}

			@Override
			public int getBatchSize() {
				return sessions.size();
			}
		});
	}

	/** $identify 绑定 upsert（首绑不覆盖：冲突只刷 last_seen_time） */
	public void upsertIdentities(List<IdentityBinding> bindings) {
		jdbc.batchUpdate(identityUpsertSql, new BatchPreparedStatementSetter() {
			@Override
			public void setValues(PreparedStatement ps, int i) throws SQLException {
				IdentityBinding b = bindings.get(i);
				ps.setLong(1, IdUtil.getSnowflakeNextId());
				ps.setString(2, b.appKey());
				ps.setString(3, b.distinctId());
				ps.setLong(4, b.userId());
				ps.setString(5, b.tenantId());
			}

			@Override
			public int getBatchSize() {
				return bindings.size();
			}
		});
	}

	/** 未见事件名自动注册（冲突只刷 last_seen_time；status 停用语义由采集端后续波次接） */
	public void upsertEventDefs(List<EventDefSeen> defs) {
		var created = insertReturning(eventDefUpsertSql, defs, 4, (ps, offset, d) -> {
			ps.setString(offset + 2, d.appKey());
			ps.setString(offset + 3, d.eventName());
			ps.setString(offset + 4, d.tenantId());
		});
		// 已存在的定义只更新最后出现时间，返回旧 id，不触发配置失效。
		for (var def : created) {
			invalidations.publish(ReplicaInvalidations.Topic.TRACK_EVENT_DEF, def.appKey() + '\0' + def.eventName());
		}
	}

	/** epoch 毫秒 → TIMESTAMPTZ 绑定值（UTC，无时区歧义） */
	private static OffsetDateTime offsetTs(long epochMs) {
		return OffsetDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneOffset.UTC);
	}
}
