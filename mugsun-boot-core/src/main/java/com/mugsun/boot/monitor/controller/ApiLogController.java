package com.mugsun.boot.monitor.controller;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.annotation.SaCheckPermission;
import com.mugsun.boot.common.constant.MonitorConstants;
import com.mugsun.boot.datasource.ReadOnly;
import com.mugsun.boot.monitor.OperatorNameLookup;
import com.mugsun.boot.monitor.entity.SysApiLog;
import com.mugsun.boot.monitor.mapper.SysApiLogMapper;
import com.mugsun.core.tool.api.R;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.mugsun.boot.common.web.PageBounds;

/**
 * 访问日志查询：全量请求流水（含慢接口标记），按租户隔离视图。
 */
@RestController
@RequestMapping("/system/api-log")
@SaCheckLogin
public class ApiLogController {

	private static final String[] LIST_COLUMNS = {
		"id", "trace_id", "title", "method", "request_method", "request_uri",
		"ip", "user_agent", "operator", "tenant_id", "status", "duration", "slow", "error_msg", "create_time"
	};

	private final SysApiLogMapper apiLogMapper;
	private final OperatorNameLookup operatorNameLookup;

	public ApiLogController(SysApiLogMapper apiLogMapper, OperatorNameLookup operatorNameLookup) {
		this.apiLogMapper = apiLogMapper;
		this.operatorNameLookup = operatorNameLookup;
	}

	@GetMapping("/page")
	@ReadOnly
	@SaCheckPermission(MonitorConstants.PERM_API_LOG_LIST)
	public R<Page<SysApiLog>> page(@RequestParam(defaultValue = "1") long pageNum,
								   @RequestParam(defaultValue = "10") long pageSize,
								   @RequestParam(required = false) Integer slow,
								   @RequestParam(required = false) String traceId,
								   @RequestParam(required = false) String uri) {
		String filterKey = String.join("|",
			slow == null ? "" : String.valueOf(slow),
			traceId == null ? "" : traceId.trim(),
			uri == null ? "" : uri.trim());
		Page<SysApiLog> page = com.mugsun.boot.common.web.HighVolumePageHelper.paginateByIdDesc(
			apiLogMapper, "sys_api_log", com.mugsun.boot.tenant.TenantContext.current(), filterKey,
			PageBounds.num(pageNum), PageBounds.size(pageSize, 500), () -> {
				QueryWrapper query = QueryWrapper.create();
				if (slow != null) {
					query.and("slow = ?", slow);
				}
				if (traceId != null && !traceId.isBlank()) {
					query.and("trace_id = ?", traceId.trim());
				}
				if (uri != null && !uri.isBlank()) {
					query.like("request_uri", PageBounds.escapeLike(uri.trim()));
				}
				return query;
			}, SysApiLog::getId, LIST_COLUMNS);
		fillOperatorName(page.getRecords());
		return R.data(page);
	}

	@GetMapping("/detail")
	@ReadOnly
	@SaCheckPermission(MonitorConstants.PERM_API_LOG_LIST)
	public R<SysApiLog> detail(@RequestParam Long id) {
		SysApiLog row = apiLogMapper.selectOneById(id);
		if (row != null) {
			fillOperatorName(java.util.List.of(row));
		}
		return R.data(row);
	}

	private void fillOperatorName(java.util.List<SysApiLog> records) {
		if (records == null || records.isEmpty()) {
			return;
		}
		java.util.Map<String, String> names = operatorNameLookup.namesOf(
			records.stream().map(SysApiLog::getOperator).toList());
		for (SysApiLog row : records) {
			String name = row.getOperator() == null ? null : names.get(row.getOperator());
			row.setOperatorName(name != null ? name : row.getOperator());
		}
	}
}
