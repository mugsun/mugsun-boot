package com.mugsun.boot.track;

import com.alicp.jetcache.anno.CacheType;
import com.alicp.jetcache.anno.Cached;
import com.mugsun.boot.common.constant.TrackConstants;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.exception.ServiceException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 漏斗分析查询服务（G103，§20）：明细限窗即席查询（不进 rollup——维度自由的任意步骤组合预聚合无法覆盖）。
 * <p><b>口径</b>（§20.1 钉死）：行为主体 actor = identity 归并 {@code coalesce(m.user_id::text, e.distinct_id)}
 * （与 UV 同口径，登录前后行为归并到同一人，不提供口径切换）；<b>有序非紧邻</b>匹配（中间可穿插其他事件）；
 * <b>转化窗口</b> = 每层步骤须在前一步触达后 windowHours 小时内触达（§20.2 逐层 JOIN 链 SQL 形态：
 * {@code ts >= tK-1 AND ts <= tK-1 + make_interval(hours => ?)}）；窗口外/乱序不算。
 * 事件窗口 = [now-days, now]，明细扫描硬限 {@value TrackConstants#FUNNEL_DAYS_MAX} 天（§2「明细下钻限时分区」）。
 * <p><b>排序键 = (received_at, id) 接收时序，非客户端 ts</b>（2026-12-14 审计 67 定案，取代 G103 旧口径）：
 * ts 是客户端自报时间，可任意伪造——排序/转化窗口若认 ts，接入方（或被盗 appKey）能把窗口外事件
 * 伪造成窗内、把乱序伪造成有序，转化率即可被刷。服务端接收时间不可伪造，故定序用它；
 * G103 的同批误杀用复合序解决：同批事件在同一毫秒内到达时以雪花 id 定序（单次上报在同一节点
 * 顺序处理、id 单调，批内即发生序），离线补发整批同窗同样保持因果；窗口条件为
 * {@code (received_at, id) >= (t_prev, i_prev)} 的字典序。ts 仅作展示与会话时长等口径，不参与定序。
 * <p><b>SQL</b>（§20.2）：层数 = steps.size() 程序化生成 CTE 链（ev → s1 → ... → sN，逐层 JOIN 键 actor），
 * 事件名/窗口/时间全部占位符参数化，禁字符串拼接；命中 idx_event_query (app_key, event_name, received_at)。
 * <p><b>租户隔离</b>：JdbcTemplate 原生 SQL + 显式租户条件（与 TrackAnalysisService 同语义：
 * null=超管查看全部；无上下文 fail-closed 抛 {@code TenantException}）；先 {@link #assertAppVisible} 校验应用归属。
 * <p><b>缓存</b>：JetCache LOCAL {@value TrackConstants#ANALYSIS_CACHE_SECONDS}s
 * （tenantKeyConvertor 自动加租户前缀，缓存层租户隔离天然成立）；自注入代理解 AOP（TrackAnalysisService 同款）。
 */
@Service
@TrackDS
public class TrackFunnelService {

	/** 身份归并 JOIN 片段（actor 精确口径；表别名固定 e/m，与 TrackAnalysisService 同片段） */
	private static final String IDENTITY_JOIN = " LEFT JOIN track_identity m"
		+ " ON m.app_key = e.app_key AND m.distinct_id = e.distinct_id"
		+ " AND m.tenant_id = e.tenant_id AND m.is_deleted = 0";

	/** 行为主体口径标记（返回值 actor 字段；v1 仅 identity 归并一种口径） */
	private static final String ACTOR_MODE_MERGED = "merged";

	private final JdbcTemplate jdbc;
	private final ObjectProvider<TrackFunnelService> self;
	private final TrackTimezoneProperties timezones;

	public TrackFunnelService(DataSource dataSource, ObjectProvider<TrackFunnelService> self,
							  TrackTimezoneProperties timezones) {
		this.timezones = timezones;
		this.jdbc = new JdbcTemplate(dataSource);
		this.self = self;
	}

	/** 漏斗查询：{steps:[{eventName, count}...按入参序], days, windowHours, actor:"merged"}（转化率前端算） */
	public Map<String, Object> funnel(String appKey, String steps, Integer days, Long windowHours) {
		appKey = assertAppKey(appKey);
		List<String> stepList = parseSteps(steps);
		int d = assertDays(days);
		long window = assertWindow(windowHours);
		String tenant = currentTenant();
		assertAppVisible(appKey, tenant);
		return self.getObject().cachedFunnel(appKey, String.join(",", stepList), d, window, tenant,
			timezones.zoneFor(tenant).getId());
	}

	@Cached(name = "track:ana:funnel:",
		key = "#appKey + ':' + #days + ':' + #windowHours + ':' + #steps + ':' + #tenant + ':' + #zoneId",
		expire = TrackConstants.ANALYSIS_CACHE_SECONDS, cacheType = CacheType.LOCAL)
	public Map<String, Object> cachedFunnel(String appKey, String steps, int days, long windowHours, String tenant,
											String zoneId) {
		// 事件名已过 CUSTOM_EVENT_NAME 白名单（不含逗号），CSV 还原保序列表
		List<String> stepList = List.of(steps.split(","));
		List<Object> args = new ArrayList<>();
		StringBuilder sql = sequence(appKey, stepList, days, windowHours, tenant, zoneId, false, args);
		// 最终逐层计数（标量子查询单行返回；count(sK) 即第 K 步转化人数）
		sql.append(" SELECT ");
		for (int k = 1; k <= stepList.size(); k++) {
			if (k > 1) {
				sql.append(", ");
			}
			sql.append("(SELECT count(*) FROM s").append(k).append(") AS \"c").append(k).append("\"");
		}

		Map<String, Object> counts = jdbc.queryForList(sql.toString(), args.toArray()).get(0);
		List<Map<String, Object>> stepRows = new ArrayList<>();
		for (int k = 1; k <= stepList.size(); k++) {
			Map<String, Object> step = new LinkedHashMap<>();
			step.put("eventName", stepList.get(k - 1));
			Object count = counts.get("c" + k);
			step.put("count", count == null ? 0L : ((Number) count).longValue());
			stepRows.add(step);
		}

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("steps", stepRows);
		result.put("days", days);
		result.put("windowHours", windowHours);
		result.put("actor", ACTOR_MODE_MERGED);
		return result;
	}

	/** 第 k 步流失 = 到达 k-1 但未到达 k。首步没有上游人群。 */
	public Map<String, Object> users(String appKey, String steps, int days, long windowHours,
									 int stepIndex, String outcome, int limit) {
		appKey = normalizeAppKey(appKey);
		List<String> events = parseSteps(steps);
		assertDays(days);
		assertWindow(windowHours);
		if (stepIndex < 0 || stepIndex >= events.size()) {
			throw new ServiceException("步骤序号超出范围。请从漏斗中选择一步");
		}
		boolean dropped = "dropped".equals(outcome);
		if (!dropped && !"converted".equals(outcome)) {
			throw new ServiceException("请选择已转化或已流失的人群");
		}
		String tenant = currentTenant();
		assertAppVisible(appKey, tenant);
		limit = Math.clamp(limit, 1, 100);
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("stepIndex", stepIndex);
		result.put("stepEvent", events.get(stepIndex));
		result.put("outcome", outcome);
		if (dropped && stepIndex == 0) {
			return TrackUserSample.page(result, limit, List.of());
		}

		List<Object> args = new ArrayList<>();
		int target = stepIndex + 1;
		int reached = dropped ? target - 1 : target;
		StringBuilder sql = sequence(appKey, events.subList(0, target), days, windowHours, tenant,
			timezones.zoneFor(tenant).getId(), true, args);
		// 层号只由校验后的索引生成。先取有限个主体，再按事件复合主键取设备、会话。
		sql.append(", sample AS (SELECT a.actor, a.t").append(reached).append(" AS at_time, a.i")
			.append(reached).append(" AS event_id, count(*) OVER () AS total FROM s").append(reached).append(" a");
		if (dropped) {
			sql.append(" WHERE NOT EXISTS (SELECT 1 FROM s").append(target).append(" b WHERE b.actor = a.actor)");
		}
		sql.append("""
			 ORDER BY at_time DESC, event_id DESC LIMIT ?)
			 SELECT s.total, e.distinct_id AS "distinctId", e.user_id::text AS "userId",
			        floor(extract(epoch FROM e.received_at) * 1000)::bigint AS "lastEventTime",
			        e.session_id AS "lastSessionId", ?::int AS "reachedStep"
			 FROM sample s JOIN ev e ON e.id = s.event_id AND e.received_at = s.at_time AND e.actor = s.actor
			 ORDER BY s.at_time DESC, s.event_id DESC
			""");
		args.add(limit);
		args.add(reached - 1);
		return TrackUserSample.page(result, limit, jdbc.queryForList(sql.toString(), args.toArray()));
	}

	private StringBuilder sequence(String appKey, List<String> stepList, int days, long windowHours,
								   String tenant, String zoneId, boolean sample, List<Object> args) {
		OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
		// 按租户时区切日：窗口从首日当地 0 点开始（原为滚动 days×24h）
		OffsetDateTime from = TrackDayWindow.of(ZoneId.of(zoneId), now.toInstant(), days).fromOffset();

		// ev CTE：窗口内 steps 事件全集（app_key + tenantFrag + received_at 窗 + event_name IN + identity LEFT JOIN）；
		// 定序键 = (received_at, id) 接收时序（审计 67），不认客户端 ts，见类 javadoc
		StringBuilder sql = new StringBuilder(
			"WITH ev AS (SELECT coalesce(m.user_id::text, e.distinct_id) AS actor, e.event_name, e.received_at, e.id"
				+ (sample ? ", e.distinct_id, m.user_id, e.session_id" : "")
				+ " FROM track_event e" + IDENTITY_JOIN
				+ " WHERE e.app_key = ? AND e.received_at >= ? AND e.received_at <= ?");
		args.addAll(List.of(appKey, from, now));
		sql.append(tenantFrag("e", tenant, args));
		sql.append(" AND e.event_name IN (").append("?, ".repeat(stepList.size() - 1)).append("?))");
		args.addAll(stepList);

		// s1 = 各 actor 首次触达 step1 的 (received_at, id)（同刻以 id 最小者为首触达）
		sql.append(", s1 AS (SELECT actor, min(received_at) AS t1,"
			+ " (array_agg(id ORDER BY received_at ASC, id ASC))[1] AS i1"
			+ " FROM ev WHERE event_name = ? GROUP BY actor)");
		args.add(stepList.get(0));
		// sK = 在 sK-1 触达后窗口小时内首次触达 stepK 的 actor（有序非紧邻；（received_at,id) 字典序 ≥ 前步，窗口外/乱序不进层）
		for (int k = 2; k <= stepList.size(); k++) {
			sql.append(", s").append(k).append(" AS (SELECT ev.actor, min(ev.received_at) AS t").append(k)
				.append(", (array_agg(ev.id ORDER BY ev.received_at ASC, ev.id ASC))[1] AS i").append(k)
				.append(" FROM ev JOIN s").append(k - 1).append(" ON ev.actor = s").append(k - 1).append(".actor")
				.append(" WHERE ev.event_name = ?")
				.append(" AND ev.received_at >= s").append(k - 1).append(".t").append(k - 1)
				.append(" AND ev.received_at <= s").append(k - 1).append(".t").append(k - 1)
				.append(" + make_interval(hours => ?)")
				.append(" AND (ev.received_at > s").append(k - 1).append(".t").append(k - 1)
				.append(" OR ev.id >= s").append(k - 1).append(".i").append(k - 1).append(")")
				.append(" GROUP BY ev.actor)");
			args.add(stepList.get(k - 1));
			args.add((int) windowHours);
		}
		return sql;
	}

	// ==================== 内部工具 ====================

	/** 步骤解析：逗号分隔 trim + 去重（保序）后 2..{@value TrackConstants#FUNNEL_STEPS_MAX} 个；
	 *  每个须满足 {@link TrackConstants#CUSTOM_EVENT_NAME} 或 ∈ {@link TrackConstants#PREDEFINED_EVENTS}，否则 400 */
	private List<String> parseSteps(String steps) {
		LinkedHashSet<String> deduped = new LinkedHashSet<>();
		if (steps != null) {
			for (String part : steps.split(",")) {
				String name = part.trim();
				if (!name.isEmpty()) {
					deduped.add(name);
				}
			}
		}
		if (deduped.isEmpty()) {
			throw new ServiceException("请至少选择两个步骤。漏斗要按顺序看转化");
		}
		if (deduped.size() < 2) {
			throw new ServiceException("步骤数不够。请再选一个不同的事件");
		}
		if (deduped.size() > TrackConstants.FUNNEL_STEPS_MAX) {
			throw new ServiceException(I18n.get("步骤超过 {0} 个了。请删到 {0} 步以内再查", TrackConstants.FUNNEL_STEPS_MAX));
		}
		for (String name : deduped) {
			if (!TrackConstants.CUSTOM_EVENT_NAME.matcher(name).matches()
				&& !TrackConstants.PREDEFINED_EVENTS.contains(name)) {
				throw new ServiceException("步骤事件名不合法。请从事件列表里重新选择");
			}
		}
		return List.copyOf(deduped);
	}

	/** 统计天数：缺省 7 天；须在 1..{@value TrackConstants#FUNNEL_DAYS_MAX}，否则说明重新选择 */
	private int assertDays(Integer days) {
		if (days == null) {
			return 7;
		}
		if (days < 1 || days > TrackConstants.FUNNEL_DAYS_MAX) {
			throw new ServiceException(I18n.get("统计天数只支持 1 到 {0} 天。请从今天、近 7 天或近 30 天里重新选择", TrackConstants.FUNNEL_DAYS_MAX));
		}
		return days;
	}

	/** 转化窗口白名单：缺省 {@value TrackConstants#FUNNEL_WINDOW_DEFAULT_HOURS}h，
	 *  必须 ∈ {@link TrackConstants#FUNNEL_WINDOW_OPTIONS_HOURS}（1/24/168），否则 400 */
	private long assertWindow(Long windowHours) {
		if (windowHours == null) {
			return TrackConstants.FUNNEL_WINDOW_DEFAULT_HOURS;
		}
		if (!TrackConstants.FUNNEL_WINDOW_OPTIONS_HOURS.contains(windowHours)) {
			throw new ServiceException("转化窗口只支持 1 小时、24 小时或 7 天。请从列表里重新选择");
		}
		return windowHours;
	}

	/** 当前请求租户（null=超管查看全部；无上下文 fail-closed 抛异常，与 Flex 租户插件同语义） */
	private String currentTenant() {
		Object[] ids = TenantContext.resolveTenantIds();
		return ids == null ? null : String.valueOf(ids[0]);
	}

	/** 租户条件片段：有租户 → 拼 {@code AND [alias.]tenant_id = ?} 并把值入参；null（查看全部）→ 空串 */
	private String tenantFrag(String alias, String tenant, List<Object> args) {
		if (tenant == null) {
			return "";
		}
		args.add(tenant);
		return " AND " + (alias == null ? "" : alias + ".") + "tenant_id = ?";
	}

	/** 应用可见性（0 行 = 不存在或他租户，400；跨租户查询 fail-closed 而非返回他租户全零假象） */
	private void assertAppVisible(String appKey, String tenant) {
		List<Object> args = new ArrayList<>(List.of(appKey));
		String sql = "SELECT count(*) FROM track_app WHERE app_key = ? AND is_deleted = 0" + tenantFrag(null, tenant, args);
		Long count = jdbc.queryForObject(sql, Long.class, args.toArray());
		if (count == null || count == 0) {
			throw new ServiceException("应用不存在或无权访问。请刷新应用列表后再看；如果这是别的租户的应用，请用那个租户的账号打开");
		}
	}

	private String normalizeAppKey(String appKey) {
		if (appKey == null || appKey.isBlank()) {
			throw new ServiceException("请先选择应用。漏斗是按应用分开的");
		}
		String key = appKey.trim();
		if (key.length() > TrackConstants.APP_KEY_MAX_LEN) {
			throw new ServiceException("应用标识无效。请从应用列表里重新选择");
		}
		// 原始 SQL 不看租户：完全没有这个应用才说明「不存在」。
		// 别的租户有同名应用时仍返回标识，再由本租户校验说明无权访问。
		return key;
	}

	private String assertAppKey(String appKey) {
		String key = normalizeAppKey(appKey);
		Long found = jdbc.queryForObject(
			"SELECT count(*) FROM track_app WHERE app_key = ? AND is_deleted = 0", Long.class, key);
		if (found == null || found == 0) {
			throw new ServiceException("应用不存在，请刷新应用列表后重试");
		}
		return key;
	}
}
