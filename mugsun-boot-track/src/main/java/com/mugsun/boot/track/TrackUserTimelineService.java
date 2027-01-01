package com.mugsun.boot.track;

import com.mugsun.boot.common.constant.TrackConstants;
import com.mugsun.boot.system.service.ParamService;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.tool.exception.ServiceException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * 用户细查时间线服务（/system/track/user/** 数据源，G102）：类级 {@link TrackDS} 路由埋点库。
 * <p><b>身份归并</b>：userId 查询拆两支 UNION ALL（原 {@code e.user_id = ? OR m.user_id = ?} 跨表 OR 无法走索引）：
 * ① {@code e.user_id = ?}（登录段，走 idx_event_user_ts_timeline）；
 * ② 匿名段：取该 user 在 track_identity 的映射设备（按 last_seen_time 新→旧，最多 {@value #MAX_MAPPED_DEVICES} 个），
 * {@code CROSS JOIN LATERAL} 逐设备按 idx_event_distinct_ts_timeline 倒扫 n+1 行，且 {@code e.user_id IS DISTINCT FROM ?}
 * 排除已被 ① 命中的行——两支不相交，UNION ALL 即按 id 去重，结果集与原 OR 口径一致。
 * 设备数超上限时只看最近活跃的设备，并在响应里返回 {@code devicesTruncated=true} 与 {@code deviceCount}（不静默截断）。
 * 两支各带 received_at 范围与游标，外层按 (ts,id) 倒序 LIMIT n+1 后再 LEFT JOIN track_session 取回放标记。
 * distinctId 直查不带归并（访客口径）。
 * <p><b>游标分页</b>：按 (ts, id) 倒序游标——ts 即页面上显示的发生时间（校时后），同 ts 以 id 定序保证翻页稳定
 * （防 offset 跳变——时间线持续写入，offset 分页会重复/漏行）；received_at 只作范围过滤（分区裁剪）；
 * 范围硬限 ≤{@value TrackConstants#TIMELINE_RANGE_MAX_MS}ms（7 天），索引 idx_event_user_ts_timeline /
 * idx_event_distinct_ts_timeline（均为 (app_key, 身份, ts, id)；父表 ON ONLY 见埋点库基线里原 T3 那一段，
 * 分区侧由 T4 迁移 CONCURRENTLY 建并 ATTACH）按游标序倒扫。
 * <p><b>租户隔离</b>：JdbcTemplate 原生 SQL + 显式租户条件（与 TrackAnalysisService 同语义：
 * null=超管查看全部；无上下文 fail-closed）。
 * <p><b>纪律</b>：本类严禁调用 Sa-Token 权限校验/业务库 DAO（@TrackDS 范围内 DB 访问全落埋点库），
 * 权限校验与操作日志留痕由控制器在进入本类前完成。
 */
@Service
@TrackDS
public class TrackUserTimelineService {

	private static final Logger log = LoggerFactory.getLogger(TrackUserTimelineService.class);

	/** 读侧解压分块大小 */
	private static final int GZIP_CHUNK_BYTES = 8192;

	/** 时间线投影列（不含会话 JOIN；recvMs/cursorTs/sortTs/rowId 为游标/排序内部列，下发前剔除） */
	private static final String TIMELINE_COLS = "SELECT e.event_id AS \"eventId\", e.event_name AS \"eventName\","
		+ " CAST(EXTRACT(EPOCH FROM e.ts) * 1000 AS BIGINT) AS \"ts\","
		+ " CAST(EXTRACT(EPOCH FROM e.client_ts) * 1000 AS BIGINT) AS \"clientTs\","
		+ " e.url_path AS \"urlPath\", e.route_path AS \"routePath\", e.duration_ms AS \"durationMs\","
		+ " e.session_id AS \"sessionId\", e.props::text AS \"props\","
		+ " (e.props->>'" + TrackConstants.PROP_BODY_REF + "') IS NOT NULL AS \"hasApiBody\","
		+ " CAST(EXTRACT(EPOCH FROM e.received_at) * 1000 AS BIGINT) AS \"recvMs\", CAST(EXTRACT(EPOCH FROM e.ts) * 1000 AS BIGINT) AS \"cursorTs\","
		+ " e.ts AS \"sortTs\", e.id AS \"rowId\""
		+ " FROM track_event e";

	/** userId 归并时最多取多少个映射设备（按 last_seen_time 新→旧），防超大用户把 LATERAL 扇出拖垮 */
	static final int MAX_MAPPED_DEVICES = 1000;

	private final JdbcTemplate jdbc;
	private final TrackApiBodyStorage storage;
	private final ParamService paramService;

	public TrackUserTimelineService(DataSource dataSource, TrackApiBodyStorage storage, ParamService paramService) {
		this.jdbc = new JdbcTemplate(dataSource);
		this.storage = storage;
		this.paramService = paramService;
	}

	/**
	 * 行为时间线游标分页：ts+id 倒序；userId 优先（identity 归并匿名期 distinct_id 行为），
	 * distinctId 为访客直查口径。返回 {records, nextCursor}——nextCursor 非空即还有下一页。
	 * 行结构：{eventId, eventName, ts, clientTs, urlPath, routePath, durationMs, sessionId,
	 * props（JSON 原文字符串，前端自解析）, hasReplay（经 track_session 标记）, hasApiBody（props 含 body_ref 即 true）}。
	 */
	public Map<String, Object> timeline(String appKey, Long userId, String distinctId,
										Long startTs, Long endTs, String cursor, Integer pageSize) {
		appKey = assertAppKey(appKey);
		if (userId == null && (distinctId == null || distinctId.isBlank())) {
			throw new ServiceException("请先选择用户。也可以切到访客，填上访客标识");
		}
		if (distinctId != null && distinctId.trim().length() > TrackConstants.DISTINCT_ID_MAX_LEN) {
			throw new ServiceException("访客标识太长。请核对后再查");
		}
		if (startTs == null || endTs == null || startTs < 0 || endTs <= startTs) {
			throw new ServiceException("请选择开始和结束时间，结束时间要晚于开始时间");
		}
		if (endTs - startTs > TrackConstants.TIMELINE_RANGE_MAX_MS) {
			throw new ServiceException("时间范围不能超过 7 天。请把开始和结束时间缩到 7 天以内再查");
		}
		long size = clampPageSize(pageSize);
		// 游标解析：{tsMs}_{rowId}（上一页末行位置；非法游标 400，防错位翻页）
		OffsetDateTime cursorTs = null;
		Long cursorId = null;
		if (cursor != null && !cursor.isBlank()) {
			int sep = cursor.indexOf('_');
			try {
				if (sep <= 0 || sep >= cursor.length() - 1) {
					throw new ServiceException("翻页参数无效。请重新查询");
				}
				cursorTs = OffsetDateTime.ofInstant(Instant.ofEpochMilli(Long.parseLong(cursor.substring(0, sep))), ZoneOffset.UTC);
				cursorId = Long.parseLong(cursor.substring(sep + 1));
				if (cursorId < 0) {
					throw new ServiceException("翻页参数无效。请重新查询");
				}
			} catch (ServiceException e) {
				throw e;
			} catch (RuntimeException e) {
				throw new ServiceException("翻页参数无效。请重新查询");
			}
		}

		String tenant = currentTenant();
		OffsetDateTime from = OffsetDateTime.ofInstant(Instant.ofEpochMilli(startTs), ZoneOffset.UTC);
		OffsetDateTime to = OffsetDateTime.ofInstant(Instant.ofEpochMilli(endTs), ZoneOffset.UTC);
		List<Object> args = new ArrayList<>();
		StringBuilder inner = new StringBuilder();
		// 设备封顶不静默：先探 MAX+1 个映射，超了就在响应里标 devicesTruncated（前端提示改按访客标识查）
		Integer deviceCount = null;
		boolean devicesTruncated = false;
		if (userId != null) {
			// 设备数探测必须绑定当前租户，防止跨租户探测其他应用的设备绑定数量
			List<Object> probeArgs = new ArrayList<>(List.of(appKey.trim(), userId));
			Integer probed = jdbc.queryForObject("SELECT count(*) FROM (SELECT 1 FROM track_identity m"
				+ " WHERE m.app_key = ? AND m.user_id = ? AND m.is_deleted = 0"
				+ tenantFrag("m", tenant, probeArgs)
				+ " LIMIT " + (MAX_MAPPED_DEVICES + 1) + ") t",
				Integer.class, probeArgs.toArray());
			int n = probed == null ? 0 : probed;
			devicesTruncated = n > MAX_MAPPED_DEVICES;
			deviceCount = Math.min(n, MAX_MAPPED_DEVICES);
		}
		if (userId != null) {
			// ① 登录段：e.user_id 直中，idx_event_user_ts_timeline 倒扫
			inner.append("SELECT b.* FROM ((");
			inner.append(TIMELINE_COLS).append(" WHERE e.app_key = ? AND e.user_id = ?");
			args.add(appKey.trim());
			args.add(userId);
			appendRangeCursor(inner, args, from, to, tenant, cursorTs, cursorId, size);
			// ② 匿名段：逐设备 LATERAL（每个 distinct_id 走 idx_event_distinct_ts_timeline 倒扫 n+1 行），设备数封顶
			inner.append(") UNION ALL (SELECT x.* FROM (SELECT m.distinct_id FROM track_identity m"
				+ " WHERE m.app_key = ? AND m.user_id = ? AND m.is_deleted = 0");
			args.add(appKey.trim());
			args.add(userId);
			inner.append(tenantFrag("m", tenant, args));
			inner.append(" ORDER BY m.last_seen_time DESC NULLS LAST, m.id DESC LIMIT " + MAX_MAPPED_DEVICES + ") d"
				+ " CROSS JOIN LATERAL (");
			inner.append(TIMELINE_COLS).append(" WHERE e.app_key = ? AND e.distinct_id = d.distinct_id AND e.user_id IS DISTINCT FROM ?");
			args.add(appKey.trim());
			args.add(userId);
			appendRangeCursor(inner, args, from, to, tenant, cursorTs, cursorId, size);
			inner.append(") x)) b ORDER BY b.\"sortTs\" DESC, b.\"rowId\" DESC LIMIT ?");
			args.add(size + 1);
		} else {
			inner.append(TIMELINE_COLS).append(" WHERE e.app_key = ? AND e.distinct_id = ?");
			args.add(appKey.trim());
			args.add(distinctId.trim());
			appendRangeCursor(inner, args, from, to, tenant, cursorTs, cursorId, size);
		}
		// 会话回放标记放到最外层：LIMIT 之后只 JOIN n+1 行
		StringBuilder sql = new StringBuilder("SELECT u.*, coalesce(s.has_replay, 0) AS \"hasReplay\" FROM (")
			.append(inner)
			.append(") u LEFT JOIN track_session s ON s.app_key = ? AND s.session_id = u.\"sessionId\" AND s.is_deleted = 0")
			.append(" ORDER BY u.\"sortTs\" DESC, u.\"rowId\" DESC");

		args.add(appKey.trim());
		List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), args.toArray());
		boolean hasMore = rows.size() > size;
		if (hasMore) {
			rows = new ArrayList<>(rows.subList(0, (int) size));
		}
		String nextCursor = null;
		if (hasMore && !rows.isEmpty()) {
			Map<String, Object> last = rows.get(rows.size() - 1);
			nextCursor = last.get("cursorTs") + "_" + last.get("rowId");
		}
		List<Map<String, Object>> records = new ArrayList<>(rows.size());
		for (Map<String, Object> row : rows) {
			row.remove("recvMs");
			row.remove("cursorTs");
			row.remove("sortTs");
			row.remove("rowId");
			records.add(row);
		}
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("records", records);
		result.put("nextCursor", nextCursor);
		if (deviceCount != null) {
			// userId 口径：本次归并的匿名设备数（≤上限）与是否超上限被截断
			result.put("deviceCount", deviceCount);
			result.put("devicesTruncated", devicesTruncated);
		}
		return result;
	}

	/** 单支公共尾：received_at 范围（分区裁剪）+ 租户 + (ts,id) 游标 + 倒序 LIMIT n+1 */
	private void appendRangeCursor(StringBuilder sql, List<Object> args, OffsetDateTime from, OffsetDateTime to,
								   String tenant, OffsetDateTime cursorTs, Long cursorId, long size) {
		sql.append(" AND e.received_at >= ? AND e.received_at <= ?");
		args.add(from);
		args.add(to);
		sql.append(tenantFrag("e", tenant, args));
		if (cursorTs != null) {
			sql.append(" AND (e.ts, e.id) < (?, ?)");
			args.add(cursorTs);
			args.add(cursorId);
		}
		sql.append(" ORDER BY e.ts DESC, e.id DESC LIMIT ?");
		args.add(size + 1);
	}

	/**
	 * 读取接口响应体明文（api-body 端点用）：按 event_id 查事件取 props.body_ref 推导对象键
	 * （api-body/{app_key}/{yyyyMM}/{event_id}.json.gz，yyyyMM 取事件 received_at 月），
	 * x-file-storage 读出后服务端解压直发明文。事件不存在/无 body_ref/对象已清理一律
	 * 「这段响应体没有采到，或已经清理」（400，不暴露存储内部错误形态）。
	 */
	public byte[] bodyJson(String appKey, String eventId) {
		if (eventId == null || eventId.isBlank()) {
			throw new ServiceException("这条记录不匹配，请重新查询后查看响应体");
		}
		String id = eventId.trim();
		if (id.length() > TrackConstants.EVENT_ID_MAX_LEN
			|| !TrackConstants.REPLAY_PATH_SAFE.matcher(id).matches()) {
			throw new ServiceException("这条记录不匹配，请重新查询后查看响应体");
		}
		String tenant = currentTenant();
		List<Object> args = new ArrayList<>(List.of(id));
		String appFilter = "";
		if (appKey != null && !appKey.isBlank()) {
			appFilter = " AND e.app_key = ?";
			args.add(appKey.trim());
		}
		List<Map<String, Object>> rows = jdbc.queryForList(
			"SELECT e.app_key, e.received_at, e.props->>'" + TrackConstants.PROP_BODY_REF + "' AS ref"
				+ " FROM track_event e WHERE e.event_id = ?" + appFilter + tenantFrag("e", tenant, args) + " LIMIT 2",
			args.toArray());
		if (rows.size() != 1 || rows.getFirst().get("ref") == null) {
			throw new ServiceException("这段响应体没有采到，或已经清理。请到接入管理确认打开了响应体采集，再重新查询");
		}
		Map<String, Object> row = rows.get(0);
		long receivedAtMs = toEpochMs(row.get("received_at"));
		byte[] gz;
		try {
			gz = storage.load((String) row.get("app_key"), receivedAtMs, (String) row.get("ref"));
		} catch (Exception e) {
			log.warn("响应体读取失败 event={}：{}", eventId, e.getMessage());
			throw new ServiceException("这段响应体没有采到，或已经清理。请到接入管理确认打开了响应体采集，再重新查询");
		}
		// 有界解压兜底（写时已按 sys_param 上限约束；读侧取参数与兜底默认的较大者，防参数调小后误杀存量）
		long maxBytes = Math.max(paramLong(TrackConstants.PARAM_API_BODY_MAX_BYTES,
			TrackConstants.DEFAULT_API_BODY_MAX_BYTES), TrackConstants.DEFAULT_API_BODY_MAX_BYTES);
		try {
			return gunzip(gz, maxBytes);
		} catch (IOException e) {
			log.warn("响应体解压失败 event={}：{}", eventId, e.getMessage());
			throw new ServiceException("这段响应体没有采到，或已经清理。请到接入管理确认打开了响应体采集，再重新查询");
		}
	}

	// ==================== 内部工具 ====================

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

	private String assertAppKey(String appKey) {
		if (appKey == null || appKey.isBlank()) {
			throw new ServiceException("请先选择应用。行为记录是按应用分开的");
		}
		String key = appKey.trim();
		if (key.length() > TrackConstants.APP_KEY_MAX_LEN) {
			throw new ServiceException("应用标识无效。请从应用列表里重新选择");
		}
		// 原始 SQL 不看租户：完全没有这个应用才说明「不存在」。
		// 别的租户有同名应用时仍返回标识，时间线按租户滤成空页。
		Long found = jdbc.queryForObject(
			"SELECT count(*) FROM track_app WHERE app_key = ? AND is_deleted = 0", Long.class, key);
		if (found == null || found == 0) {
			throw new ServiceException("应用不存在，请刷新应用列表后重试");
		}
		return key;
	}

	private long clampPageSize(Integer pageSize) {
		if (pageSize == null || pageSize < 1) {
			return TrackConstants.TIMELINE_DEFAULT_PAGE_SIZE;
		}
		return Math.min(pageSize, TrackConstants.TIMELINE_PAGE_SIZE_MAX);
	}

	/** TIMESTAMPTZ 列 → epoch 毫秒（驱动按配置可能给 Timestamp 或 OffsetDateTime，统一收口） */
	private long toEpochMs(Object value) {
		if (value instanceof Timestamp ts) {
			return ts.toInstant().toEpochMilli();
		}
		if (value instanceof OffsetDateTime odt) {
			return odt.toInstant().toEpochMilli();
		}
		throw new ServiceException("事件时间字段异常");
	}

	/** 有界解压（写时已按 sys_param 上限约束，读侧同界兜底防 zip 炸弹） */
	private byte[] gunzip(byte[] raw, long maxBytes) throws IOException {
		try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(raw));
			 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
			byte[] chunk = new byte[GZIP_CHUNK_BYTES];
			long total = 0;
			int n;
			while ((n = gzip.read(chunk)) != -1) {
				total += n;
				if (total > maxBytes) {
					throw new IOException("响应体解压后超界");
				}
				out.write(chunk, 0, n);
			}
			return out.toByteArray();
		}
	}

	/** sys_param 取长整（缺失/非法/小于 1 回退兜底默认） */
	private long paramLong(String key, long defaultValue) {
		String value = paramService.getValue(key);
		if (value == null) {
			return defaultValue;
		}
		try {
			long parsed = Long.parseLong(value.trim());
			return parsed < 1 ? defaultValue : parsed;
		} catch (NumberFormatException e) {
			return defaultValue;
		}
	}
}
