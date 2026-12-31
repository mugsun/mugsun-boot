package com.mugsun.boot.track;

import com.alicp.jetcache.anno.CacheType;
import com.alicp.jetcache.anno.Cached;
import com.mugsun.boot.common.constant.TrackConstants;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.tool.exception.ServiceException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 留存分析查询服务（G103，§20）：新客留存（首访日起）明细限窗即席查询（不进 rollup，同漏斗）。
 * <p><b>口径</b>（§20.1 钉死）：行为主体 actor = identity 归并 {@code coalesce(m.user_id::text, e.distinct_id)}
 * （与 UV 同口径）；cohort = 窗口内<b>新客</b>（actor 首活跃日落在 cohort 窗口内 <b>且</b> 首活跃日 &gt; 回看窗首日——
 * 回看窗 {@value TrackConstants#RETENTION_LOOKBACK_DAYS} 天，首日截断的 actor 保守排除，宁可漏不可假新客）；
 * 活跃 = 当天有任意事件（不加事件过滤，与「活跃」字面一致）；回访网格 = cohort 日 × D+0..D+(days-1)。
 * <p><b>时间</b>：按租户时区切日（{@code (received_at AT TIME ZONE <zone>)::date}，zone 取 mugsun.track.timezone，
 * 缺省 Asia/Shanghai；「今天」从当地 0 点开始）。cohort 窗口 = [todayLocal-(days-1), todayLocal]。
 * 留存始终直查明细 track_event（不走 UTC 日表），扫描跨度 = days + 回看 {@value TrackConstants#RETENTION_LOOKBACK_DAYS} 天，
 * 故 days <b>钳制</b>到 1..{@value TrackConstants#RETENTION_DAYS_MAX}（超上限按上限查，响应 clamped=true；缺省/&lt;1 为 7）。
 * 响应带 zone（IANA 时区）与 today（当地今天 yyyy-MM-dd），前端据此标注口径。
 * <p><b>SQL</b>（§20.2 单窗双扫）：单次 SQL 多层 CTE——ev（[回看窗首日, now] actor/day 去重集，identity LEFT JOIN）
 * → first（actor min(day)）→ cohort（首活跃日 ∈ cohort 窗 且 &gt; 回看窗首日）→ retained（cohort JOIN ev ON actor 相同
 * 且 day BETWEEN first_day AND first_day+days-1）→ 按 first_day/day 聚合；仅返回 cohortSize&gt;0 的行。
 * 参数全占位符，命中人查索引 + 分区裁剪。
 * <p><b>租户隔离/缓存</b>：与 TrackFunnelService 同范式（显式租户条件 fail-closed + assertAppVisible；
 * JetCache LOCAL {@value TrackConstants#ANALYSIS_CACHE_SECONDS}s，自注入代理解 AOP）。
 */
@Service
@TrackDS
public class TrackRetentionService {

	/** 身份归并 JOIN 片段（actor 精确口径；表别名固定 e/m，与 TrackAnalysisService 同片段） */
	private static final String IDENTITY_JOIN = " LEFT JOIN track_identity m"
		+ " ON m.app_key = e.app_key AND m.distinct_id = e.distinct_id"
		+ " AND m.tenant_id = e.tenant_id AND m.is_deleted = 0";

	private final JdbcTemplate jdbc;
	private final ObjectProvider<TrackRetentionService> self;
	private final TrackTimezoneProperties timezones;

	public TrackRetentionService(DataSource dataSource, ObjectProvider<TrackRetentionService> self,
								 TrackTimezoneProperties timezones) {
		this.timezones = timezones;
		this.jdbc = new JdbcTemplate(dataSource);
		this.self = self;
	}

	/**
	 * 留存查询：{rows:[{cohortDate:"yyyy-MM-dd", cohortSize, retained:{offset数字字符串: n}}...按 cohortDate 升序],
	 * days（生效天数）, zone, today, clamped（请求天数超上限被钳制时 true）}
	 */
	public Map<String, Object> retention(String appKey, Integer days) {
		appKey = assertAppKey(appKey);
		int d = clampDays(days);
		String tenant = currentTenant();
		assertAppVisible(appKey, tenant);
		Map<String, Object> result = new LinkedHashMap<>(
			self.getObject().cachedRetention(appKey, d, tenant, timezones.zoneFor(tenant).getId()));
		result.put("clamped", days != null && days > TrackConstants.RETENTION_DAYS_MAX);
		return result;
	}

	@Cached(name = "track:ana:retention:", key = "#appKey + ':' + #days + ':' + #tenant + ':' + #zoneId",
		expire = TrackConstants.ANALYSIS_CACHE_SECONDS, cacheType = CacheType.LOCAL)
	public Map<String, Object> cachedRetention(String appKey, int days, String tenant, String zoneId) {
		OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
		LocalDate todayLocal = now.atZoneSameInstant(ZoneId.of(zoneId)).toLocalDate();
		List<Object> args = new ArrayList<>();
		StringBuilder sql = cohorts(appKey, days, tenant, zoneId, now, todayLocal, false, args);
		sql.append(", cs AS (SELECT first_day, count(*) AS cohort_size FROM cohort GROUP BY first_day)");
		// retained：cohort  actor 在 [first_day, first_day+days-1] 内的活跃日（D+0 恒存在 = cohort_size）
		sql.append(", retained AS (SELECT c.first_day, (ev.day - c.first_day) AS day_offset, count(*) AS n"
			+ " FROM cohort c JOIN ev ON ev.actor = c.actor"
			+ " AND ev.day BETWEEN c.first_day AND c.first_day + ?"
			+ " GROUP BY c.first_day, ev.day)");
		args.add(days - 1);
		sql.append(" SELECT to_char(cs.first_day, 'YYYY-MM-DD') AS \"cohortDate\", cs.cohort_size AS \"cohortSize\","
			+ " r.day_offset AS \"offset\", r.n FROM cs JOIN retained r ON r.first_day = cs.first_day"
			+ " ORDER BY cs.first_day, r.day_offset");

		List<Map<String, Object>> grid = jdbc.queryForList(sql.toString(), args.toArray());

		// 聚合行（first_day × offset）→ 每 cohort 日一行：retained map 按 offset 升序（SQL 已保序，LinkedHashMap 承接）
		List<Map<String, Object>> rows = new ArrayList<>();
		Map<String, Object> current = null;
		Map<String, Long> currentRetained = null;
		String currentDate = null;
		for (Map<String, Object> row : grid) {
			String date = (String) row.get("cohortDate");
			if (!date.equals(currentDate)) {
				currentDate = date;
				currentRetained = new LinkedHashMap<>();
				current = new LinkedHashMap<>();
				current.put("cohortDate", date);
				Object size = row.get("cohortSize");
				current.put("cohortSize", size == null ? 0L : ((Number) size).longValue());
				current.put("retained", currentRetained);
				rows.add(current);
			}
			Object n = row.get("n");
			currentRetained.put(String.valueOf(((Number) row.get("offset")).intValue()),
				n == null ? 0L : ((Number) n).longValue());
		}

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("rows", rows);
		result.put("days", days);
		result.put("zone", zoneId);
		result.put("today", todayLocal.toString());
		return result;
	}

	// ==================== 内部工具 ====================

	/** 仅对已进入观察期的日期划分留存/流失。D+0 为首次活跃，未来日期不计流失。 */
	public Map<String, Object> users(String appKey, int days, String cohortDate, int dayOffset,
									 String outcome, int limit) {
		appKey = normalizeAppKey(appKey);
		if (days < 1 || days > TrackConstants.RETENTION_DAYS_MAX) {
			throw new ServiceException("留存统计天数请填写 1 到 30 之间的整数");
		}
		if (dayOffset < 0 || dayOffset > days) {
			throw new ServiceException("回访天数不能小于 0 或超过统计天数");
		}
		boolean retained = "retained".equals(outcome);
		if (!retained && !"churned".equals(outcome)) {
			throw new ServiceException("请选择留存或流失的人群");
		}
		LocalDate date;
		try {
			date = LocalDate.parse(cohortDate == null ? "" : cohortDate);
		} catch (DateTimeParseException e) {
			throw new ServiceException("新客日期请按年、月、日填写，例如 2026-01-01");
		}
		if (date.getYear() < 1 || date.getYear() > 9999 || !date.toString().equals(cohortDate)) {
			throw new ServiceException("新客日期请按年、月、日填写，例如 2026-01-01");
		}
		String tenant = currentTenant();
		assertAppVisible(appKey, tenant);
		limit = Math.clamp(limit, 1, 100);
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("cohortDate", date.toString());
		result.put("dayOffset", dayOffset);
		result.put("outcome", outcome);
		ZoneId zone = timezones.zoneFor(tenant);
		OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
		LocalDate today = now.atZoneSameInstant(zone).toLocalDate();
		if (date.isBefore(today.minusDays(days - 1L)) || date.isAfter(today)) {
			result.put("cohortSize", 0L);
			return TrackUserSample.page(result, limit, List.of());
		}

		List<Object> args = new ArrayList<>();
		StringBuilder sql = cohorts(appKey, days, tenant, zone.getId(), now, today, true, args);
		// 先按主体统计，再限制样本量。目标日首条事件（流失则取新客首条）用 id 打破同刻并列。
		sql.append("""
			, activity AS (
			    SELECT c.actor, min(e.received_at) AS first_at,
			           min(e.received_at) FILTER (WHERE e.day = ?) AS return_at
			    FROM cohort c JOIN ev e ON e.actor = c.actor WHERE c.first_day = ? GROUP BY c.actor
			), sample AS (
			    SELECT a.*, count(*) OVER () AS total FROM activity a
			    WHERE ? AND (a.return_at IS NOT NULL) = ?
			    ORDER BY coalesce(a.return_at, a.first_at) DESC, a.actor LIMIT ?
			), picked AS (
			    SELECT DISTINCT ON (s.actor) s.*, e.distinct_id, e.user_id, e.session_id
			    FROM sample s JOIN ev e ON e.actor = s.actor AND e.received_at = coalesce(s.return_at, s.first_at)
			    ORDER BY s.actor, e.id
			)
			SELECT c.n AS "cohortSize", coalesce(p.total, 0) AS total,
			       p.distinct_id AS "distinctId", p.user_id::text AS "userId",
			       floor(extract(epoch FROM p.first_at) * 1000)::bigint AS "firstTime",
			       floor(extract(epoch FROM p.return_at) * 1000)::bigint AS "returnTime",
			       p.session_id AS "lastSessionId", (p.return_at IS NOT NULL) AS retained
			FROM (SELECT count(*) AS n FROM activity) c LEFT JOIN picked p ON true
			ORDER BY coalesce(p.return_at, p.first_at) DESC, p.actor
			""");
		LocalDate target = date.plusDays(dayOffset);
		args.add(target);
		args.add(date);
		args.add(!target.isAfter(today));
		args.add(retained);
		args.add(limit);
		List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), args.toArray());
		result.put("cohortSize", rows.isEmpty() ? 0L : rows.getFirst().get("cohortSize"));
		return TrackUserSample.page(result, limit, rows);
	}

	private StringBuilder cohorts(String appKey, int days, String tenant, String zoneId, OffsetDateTime now,
								  LocalDate todayLocal, boolean sample, List<Object> args) {
		ZoneId zone = ZoneId.of(zoneId);
		LocalDate cohortStart = todayLocal.minusDays(days - 1L);
		LocalDate lookbackStart = cohortStart.minusDays(TrackConstants.RETENTION_LOOKBACK_DAYS);
		OffsetDateTime evFrom = lookbackStart.atStartOfDay(zone).toOffsetDateTime();

		StringBuilder sql = new StringBuilder(
			"WITH ev AS (SELECT " + (sample ? "e.id, e.received_at, e.distinct_id, m.user_id, e.session_id, " : "DISTINCT ")
				+ "coalesce(m.user_id::text, e.distinct_id) AS actor,"
				+ " (e.received_at AT TIME ZONE ?)::date AS day"
				+ " FROM track_event e" + IDENTITY_JOIN
				+ " WHERE e.app_key = ? AND e.received_at >= ? AND e.received_at <= ?");
		args.addAll(List.of(zoneId, appKey, evFrom, now));
		sql.append(tenantFrag("e", tenant, args));
		sql.append("), first AS (SELECT actor, min(day) AS first_day FROM ev GROUP BY actor)");
		// cohort：首活跃日 ∈ cohort 窗 且 > 回看窗首日（首日截断无法判定新老，保守排除——宁漏不假新客）
		sql.append(", cohort AS (SELECT actor, first_day FROM first"
			+ " WHERE first_day >= ? AND first_day <= ? AND first_day > ?)");
		args.add(cohortStart);
		args.add(todayLocal);
		args.add(lookbackStart);
		return sql;
	}

	/** days 钳制：缺省/非法 7 天，上限 {@value TrackConstants#RETENTION_DAYS_MAX}（照 clampDays 模式） */
	private int clampDays(Integer days) {
		if (days == null || days < 1) {
			return 7;
		}
		return Math.min(days, TrackConstants.RETENTION_DAYS_MAX);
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
			throw new ServiceException("请先选择应用。留存是按应用分开的");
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
