package com.mugsun.boot.log;

import com.mugsun.boot.config.BizTables;
import com.mugsun.boot.gen.DbDialects;
import com.mugsun.boot.gen.SqlDialect;
import com.mugsun.boot.log.entity.SysLoginLog;
import com.mugsun.boot.log.entity.SysOperLog;
import com.mugsun.boot.log.mapper.SysLoginLogMapper;
import com.mugsun.boot.log.mapper.SysOperLogMapper;
import com.mugsun.boot.log.spi.WorkbenchLogPort;
import com.mugsun.boot.tenant.TenantContext;
import com.mybatisflex.core.query.QueryWrapper;
import com.mybatisflex.core.row.Db;
import com.mybatisflex.core.row.Row;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工作台日志只读查询本地实现：基于六方言安全 SQL 与 MyBatis-Flex 查询登录/操作日志。
 */
@Service
public class LocalWorkbenchLogPort implements WorkbenchLogPort {

	private static final Logger log = LoggerFactory.getLogger(LocalWorkbenchLogPort.class);
	private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
	private static final int LOGIN_SUCCESS_STATUS = 1;
	private static final int MAX_RECENT_OPS_LIMIT = 50;

	private final SysLoginLogMapper loginLogMapper;
	private final SysOperLogMapper operLogMapper;

	public LocalWorkbenchLogPort(SysLoginLogMapper loginLogMapper, SysOperLogMapper operLogMapper) {
		this.loginLogMapper = loginLogMapper;
		this.operLogMapper = operLogMapper;
	}

	@Override
	public List<Map<String, Object>> activity7d(String tenantId) {
		return activity(tenantId, 7);
	}

	List<Map<String, Object>> activity7d(String tenantId, LocalDate today) {
		return activity(tenantId, 7, today);
	}

	@Override
	public List<Map<String, Object>> activity(String tenantId, int days) {
		return activity(tenantId, days, LocalDate.now());
	}

	List<Map<String, Object>> activity(String tenantId, int requestedDays, LocalDate today) {
		int days = WorkbenchLogPort.normalizeDays(requestedDays);
		String scopedTenant = normalizeTenant(tenantId);
		LocalDate startDay = today.minusDays(days - 1L);
		LocalDateTime since = startDay.atStartOfDay();
		SqlDialect dialect = DbDialects.current();
		List<Row> loginRows = queryDailyCounts(
			loginActivitySql(dialect, BizTables.of("sys_login_log"), scopedTenant != null),
			scopedTenant, since, "sys_login_log");
		List<Row> operRows = queryDailyCounts(
			operActivitySql(dialect, BizTables.of("sys_oper_log"), scopedTenant != null),
			scopedTenant, since, "sys_oper_log");
		return mergeActivity(today, days, loginRows, operRows);
	}

	@Override
	public Map<String, Object> myLastLogin(String username, String userTenantId) {
		if (username == null || username.isBlank()) {
			return null;
		}
		String scopedTenant = normalizeTenant(userTenantId);
		List<SysLoginLog> rows;
		if (scopedTenant != null) {
			QueryWrapper q = QueryWrapper.create()
				.eq("username", username)
				.eq("status", LOGIN_SUCCESS_STATUS)
				.orderBy("id", false)
				.limit(2);
			rows = TenantContext.execute(scopedTenant, () -> loginLogMapper.selectListByQuery(q));
		} else {
			QueryWrapper q = QueryWrapper.create()
				.eq("username", username)
				.eq("status", LOGIN_SUCCESS_STATUS)
				.isNull("tenant_id")
				.orderBy("id", false)
				.limit(2);
			rows = TenantContext.ignore(() -> loginLogMapper.selectListByQuery(q));
		}
		if (rows == null || rows.isEmpty()) {
			return null;
		}
		SysLoginLog target = rows.size() >= 2 ? rows.get(1) : rows.get(0);
		LocalDateTime time = target.getLoginTime() != null ? target.getLoginTime() : target.getCreateTime();
		Map<String, Object> item = new LinkedHashMap<>();
		item.put("loginTime", time == null ? null : TIME_FMT.format(time));
		item.put("ip", target.getIp());
		item.put("loginLocation", target.getLoginLocation());
		item.put("browser", target.getBrowser());
		item.put("os", target.getOs());
		return item;
	}

	@Override
	public List<Map<String, Object>> myRecentOps(String operatorId, String tenantId, int limit) {
		if (operatorId == null || operatorId.isBlank() || limit <= 0) {
			return List.of();
		}
		int capped = Math.min(limit, MAX_RECENT_OPS_LIMIT);
		String scopedTenant = normalizeTenant(tenantId);
		QueryWrapper q = QueryWrapper.create()
			.select("id", "title", "request_method", "status", "duration", "create_time")
			.eq("operator", operatorId)
			.orderBy("id", false)
			.limit(capped);
		List<SysOperLog> rows = scopedTenant == null
			? TenantContext.ignore(() -> operLogMapper.selectListByQuery(q))
			: TenantContext.execute(scopedTenant, () -> operLogMapper.selectListByQuery(q));
		if (rows == null || rows.isEmpty()) {
			return List.of();
		}
		List<Map<String, Object>> result = new ArrayList<>(rows.size());
		for (SysOperLog row : rows) {
			if (row == null) {
				continue;
			}
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("title", row.getTitle());
			item.put("requestMethod", row.getRequestMethod());
			item.put("status", row.getStatus());
			item.put("duration", row.getDuration());
			item.put("createTime", row.getCreateTime() == null ? null : TIME_FMT.format(row.getCreateTime()));
			result.add(item);
		}
		return result;
	}

	static String loginActivitySql(SqlDialect dialect, String table, boolean hasTenant) {
		String dayExpr = dialect.truncateDate("login_time");
		return "SELECT " + dayExpr + " AS \"d\", count(*) AS \"c\" FROM " + table
			+ " WHERE is_deleted = 0" + (hasTenant ? " AND tenant_id = ?" : "")
			+ " AND login_time >= ? GROUP BY " + dayExpr;
	}

	static String operActivitySql(SqlDialect dialect, String table, boolean hasTenant) {
		String dayExpr = dialect.truncateDate("create_time");
		return "SELECT " + dayExpr + " AS \"d\", count(*) AS \"c\" FROM " + table
			+ " WHERE is_deleted = 0" + (hasTenant ? " AND tenant_id = ?" : "")
			+ " AND create_time >= ? GROUP BY " + dayExpr;
	}

	static List<Map<String, Object>> mergeActivity7d(LocalDate today, List<Row> loginRows, List<Row> operRows) {
		return mergeActivity(today, 7, loginRows, operRows);
	}

	private static List<Map<String, Object>> mergeActivity(LocalDate today, int days, List<Row> loginRows, List<Row> operRows) {
		Map<String, Long> loginCounts = toDayCountMap(loginRows);
		Map<String, Long> operCounts = toDayCountMap(operRows);
		LocalDate startDay = today.minusDays(days - 1L);
		List<Map<String, Object>> result = new ArrayList<>(days);
		for (int i = 0; i < days; i++) {
			String day = startDay.plusDays(i).toString();
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("date", day);
			item.put("loginCount", loginCounts.getOrDefault(day, 0L));
			item.put("operCount", operCounts.getOrDefault(day, 0L));
			result.add(item);
		}
		return result;
	}

	private List<Row> queryDailyCounts(String sql, String tenantId, LocalDateTime since, String label) {
		try {
			return tenantId == null
				? Db.selectListBySql(sql, since)
				: Db.selectListBySql(sql, tenantId, since);
		} catch (RuntimeException e) {
			log.warn("工作台查询 {} 活跃趋势失败（已按 0 降级）：{}", label, e.getMessage());
			return List.of();
		}
	}

	private static Map<String, Long> toDayCountMap(List<Row> rows) {
		Map<String, Long> map = new HashMap<>();
		if (rows == null) {
			return map;
		}
		for (Row row : rows) {
			if (row == null) {
				continue;
			}
			Object dayObj = getIgnoreCase(row, "d");
			String day = formatDayKey(dayObj);
			if (day == null) {
				continue;
			}
			map.merge(day, longVal(row, "c"), Long::sum);
		}
		return map;
	}

	private static String formatDayKey(Object dayObj) {
		if (dayObj == null) {
			return null;
		}
		if (dayObj instanceof LocalDate ld) {
			return ld.toString();
		}
		if (dayObj instanceof LocalDateTime ldt) {
			return ldt.toLocalDate().toString();
		}
		if (dayObj instanceof java.sql.Date sqlDate) {
			return sqlDate.toLocalDate().toString();
		}
		if (dayObj instanceof java.sql.Timestamp ts) {
			return ts.toLocalDateTime().toLocalDate().toString();
		}
		String day = String.valueOf(dayObj).trim();
		if (day.isEmpty()) {
			return null;
		}
		return day.length() > 10 ? day.substring(0, 10) : day;
	}

	private static Object getIgnoreCase(Row row, String col) {
		Object v = row.get(col);
		if (v == null) {
			v = row.get(col.toUpperCase(java.util.Locale.ROOT));
		}
		if (v == null) {
			v = row.get(col.toLowerCase(java.util.Locale.ROOT));
		}
		return v;
	}

	private static long longVal(Row row, String col) {
		Object v = getIgnoreCase(row, col);
		if (v instanceof Number n) {
			return n.longValue();
		}
		if (v instanceof String s && !s.isBlank()) {
			try {
				return Long.parseLong(s.trim());
			} catch (NumberFormatException ignored) {
				return 0L;
			}
		}
		return 0L;
	}

	private static String normalizeTenant(String tenantId) {
		return (tenantId == null || tenantId.isBlank()) ? null : tenantId.trim();
	}
}
