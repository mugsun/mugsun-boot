package com.mugsun.boot.monitor;

import cn.dev33.satoken.stp.StpUtil;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.mugsun.boot.common.constant.MonitorConstants;
import com.mugsun.boot.monitor.entity.SysApiLog;
import com.mugsun.boot.monitor.entity.SysErrorLog;
import com.mugsun.boot.monitor.mapper.SysApiLogMapper;
import com.mugsun.boot.monitor.mapper.SysErrorLogMapper;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.tenant.TenantValidator;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.query.QueryWrapper;
import com.mybatisflex.core.query.RawQueryColumn;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** 只用日志表中真实的链路字段精确关联，不以业务编号、路径或时间相近推断关联。 */
@Service
public class TraceLogService {

	private static final int LIMIT = 50;
	private final SysApiLogMapper api;
	private final SysErrorLogMapper error;
	private final TenantValidator tenantValidator;

	public TraceLogService(SysApiLogMapper api, SysErrorLogMapper error, TenantValidator tenantValidator) {
		this.api = api;
		this.error = error;
		this.tenantValidator = tenantValidator;
	}

	public record Timeline(String traceId, long total, boolean truncated, Counts counts, List<Event> events,
						   List<String> allowedSources) {
	}

	public record Counts(long oper, long api, long error, long usual, long audit) {
	}

	@JsonInclude(JsonInclude.Include.ALWAYS)
	public record Event(String source, Long id, @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime timestamp,
						String title, Integer status, Long durationMs, String operator, String path, String method,
						String summary) {
	}

	public Timeline timeline(String rawId) {
		String traceId = rawId == null ? "" : rawId.strip();
		if (traceId.isEmpty() || traceId.length() > 128) {
			throw new ServiceException("链路编号不能为空，且不能超过 128 个字符");
		}
		String tenant = TenantContext.current();
		if (tenant == null || tenant.isBlank()) {
			throw new ServiceException("当前会话缺少租户上下文，请重新登录");
		}

		// 套餐可能只购买了其中一种日志。聚合入口也要逐个来源校验。
		List<Event> events = new ArrayList<>();
		List<String> allowedSources = new ArrayList<>(2);
		long apiCount = 0;
		long errorCount = 0;
		if (StpUtil.hasPermission(MonitorConstants.PERM_API_LOG_LIST)
			&& tenantValidator.validateForPath(tenant, "/system/api-log/page") == null) {
			allowedSources.add("api");
			apiCount = apiEvents(tenant, traceId, events);
		}
		if (StpUtil.hasPermission(MonitorConstants.PERM_ERROR_LOG_LIST)
			&& tenantValidator.validateForPath(tenant, "/system/error-log/page") == null) {
			allowedSources.add("error");
			errorCount = errorEvents(tenant, traceId, events);
		}
		events.sort(Comparator.comparing(Event::timestamp, Comparator.nullsLast(Comparator.naturalOrder()))
			.thenComparing(Event::source).thenComparing(Event::id));
		long total = apiCount + errorCount;
		// 操作、通用、审计三表没有 trace_id / request_id。log_id 是业务编号，审计表还缺少租户列。
		return new Timeline(traceId, total, total > events.size(), new Counts(0, apiCount, errorCount, 0, 0),
			events, allowedSources);
	}

	private long apiEvents(String tenant, String traceId, List<Event> events) {
		List<SysApiLog> rows = api.selectListByQuery(earliest(tenant, traceId).select("id", "create_time", "title", "status",
			"duration", "operator", "request_uri", "request_method", "error_msg"));
		for (SysApiLog row : rows) {
			events.add(new Event("api", row.getId(), row.getCreateTime(), row.getTitle(), row.getStatus(),
				row.getDuration(), row.getOperator(), row.getRequestUri(), row.getRequestMethod(), row.getErrorMsg()));
		}
		return rows.size() < LIMIT ? rows.size() : api.selectCountByQuery(matching(tenant, traceId));
	}

	private long errorEvents(String tenant, String traceId, List<Event> events) {
		List<SysErrorLog> rows = error.selectListByQuery(earliest(tenant, traceId).select("id", "create_time",
			"exception_class", "status", "operator", "request_uri", "request_method", "message"));
		for (SysErrorLog row : rows) {
			events.add(new Event("error", row.getId(), row.getCreateTime(), row.getExceptionClass(), row.getStatus(),
				null, row.getOperator(), row.getRequestUri(), row.getRequestMethod(), row.getMessage()));
		}
		return rows.size() < LIMIT ? rows.size() : error.selectCountByQuery(matching(tenant, traceId));
	}

	private static QueryWrapper matching(String tenant, String traceId) {
		return QueryWrapper.create().eq("tenant_id", tenant).eq("trace_id", traceId);
	}

	private static QueryWrapper earliest(String tenant, String traceId) {
		return matching(tenant, traceId)
			.orderBy(new RawQueryColumn("CASE WHEN create_time IS NULL THEN 1 ELSE 0 END").asc())
			.orderBy("create_time", true).orderBy("id", true).limit(LIMIT);
	}
}
