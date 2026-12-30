package com.mugsun.boot.log.controller;

import cn.dev33.satoken.annotation.SaCheckLogin;
import com.mugsun.core.datasource.ReadOnly;
import com.mugsun.boot.log.entity.SysOperLog;
import com.mugsun.boot.log.mapper.SysOperLogMapper;
import com.mugsun.core.tool.api.R;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.web.bind.annotation.*;
import com.mugsun.boot.common.web.PageBounds;

/**
 * 操作日志查询（含错误日志：按 status 区分成功/失败）
 */
@RestController
@RequestMapping("/system/oper-log")
@SaCheckLogin
public class SysOperLogController {

	private static final String[] LIST_COLUMNS = {
		"id", "title", "method", "request_method", "request_uri",
		"operator", "ip", "duration", "status", "create_time", "tenant_id", "record_hash"
	};

	private final SysOperLogMapper operLogMapper;
	private final com.mugsun.boot.log.OperationLogService operationLogService;
	private final com.mugsun.boot.system.spi.OrgDirectoryPort orgDirectory;

	public SysOperLogController(SysOperLogMapper operLogMapper,
								com.mugsun.boot.log.OperationLogService operationLogService,
								com.mugsun.boot.system.spi.OrgDirectoryPort orgDirectory) {
		this.operLogMapper = operLogMapper;
		this.operationLogService = operationLogService;
		this.orgDirectory = orgDirectory;
	}

	@GetMapping("/page")
	@ReadOnly
	@cn.dev33.satoken.annotation.SaCheckPermission("sys:oper-log:list")
	public R<Page<SysOperLog>> page(@RequestParam(defaultValue = "1") long pageNum,
									@RequestParam(defaultValue = "10") long pageSize,
									@RequestParam(required = false) String title,
									@RequestParam(required = false) String operator,
									@RequestParam(required = false) Integer status,
									@RequestParam(required = false) String beginTime,
									@RequestParam(required = false) String endTime) {
		long safeNum = PageBounds.num(pageNum);
		long safeSize = PageBounds.size(pageSize, 500);
		java.util.List<String> operatorIds = null;
		if (operator != null && !operator.isBlank()) {
			// 操作人按用户名/昵称模糊解析为 id 集再过滤（库内 operator 存用户 id 非姓名）；无匹配即空页
			operatorIds = orgDirectory.findUserIdsByKeyword(operator)
				.stream().map(String::valueOf).toList();
			if (operatorIds.isEmpty()) {
				return R.data(new Page<>(java.util.List.of(), safeNum, safeSize, 0));
			}
		}
		final java.util.List<String> resolvedOps = operatorIds;
		final java.time.LocalDateTime begin = (beginTime != null && !beginTime.isBlank()) ? parseTime(beginTime) : null;
		final java.time.LocalDateTime end = (endTime != null && !endTime.isBlank()) ? parseTime(endTime) : null;
		String filterKey = String.join("|",
			title == null ? "" : title.trim(),
			operator == null ? "" : operator.trim(),
			status == null ? "" : String.valueOf(status),
			beginTime == null ? "" : beginTime.trim(),
			endTime == null ? "" : endTime.trim());
		Page<SysOperLog> page = com.mugsun.boot.common.web.HighVolumePageHelper.paginateByIdDesc(
			operLogMapper, "sys_oper_log", com.mugsun.boot.tenant.TenantContext.current(), filterKey,
			safeNum, safeSize, () -> {
				QueryWrapper q = QueryWrapper.create();
				if (title != null && !title.isBlank()) {
					q.like("title", PageBounds.escapeLike(title.trim()));
				}
				if (resolvedOps != null) {
					q.in("operator", resolvedOps);
				}
				if (status != null) {
					q.and("status = ?", status);
				}
				if (begin != null) {
					q.ge("create_time", begin);
				}
				if (end != null) {
					q.le("create_time", end);
				}
				return q;
			}, SysOperLog::getId, LIST_COLUMNS);
		enrichOperatorName(page.getRecords());
		return R.data(page);
	}

	/** 操作人显示名富化：批量解析 id→昵称(用户名兜底)，用户已删回退原 id（防 N+1） */
	private void enrichOperatorName(java.util.List<SysOperLog> records) {
		if (records == null || records.isEmpty()) {
			return;
		}
		java.util.Set<Long> ids = new java.util.HashSet<>();
		for (SysOperLog r : records) {
			if (r.getOperator() != null && r.getOperator().matches("\\d+")) {
				ids.add(Long.valueOf(r.getOperator()));
			}
		}
		java.util.Map<Long, String> nameMap = ids.isEmpty()
			? java.util.Map.of()
			: orgDirectory.findDisplayNamesByIds(ids);
		for (SysOperLog r : records) {
			String name = r.getOperator() != null && r.getOperator().matches("\\d+")
				? nameMap.get(Long.valueOf(r.getOperator()))
				: null;
			r.setOperatorName(name != null ? name : r.getOperator());
		}
	}

	/** 查询时间解析：'yyyy-MM-dd HH:mm:ss' → LocalDateTime（与库列类型对齐，防驱动类型推断差异） */
	private java.time.LocalDateTime parseTime(String raw) {
		try {
			return java.time.LocalDateTime.parse(raw.trim(),
				java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
		} catch (java.time.format.DateTimeParseException e) {
			throw new com.mugsun.core.tool.exception.ServiceException("时间格式不正确");
		}
	}

	@GetMapping("/detail")
	@ReadOnly
	@cn.dev33.satoken.annotation.SaCheckPermission("sys:oper-log:list")
	public R<SysOperLog> detail(@RequestParam Long id) {
		SysOperLog row = operLogMapper.selectOneById(id);
		if (row != null) {
			enrichOperatorName(java.util.List.of(row));
		}
		return R.data(row);
	}

	/** 审计完整性验签：重算哈希链 + 验证 SM2 签名，检出篡改并定位首个被篡改记录。
	 *  仅平台超管可触发；传 {@code tenantId} 按租户独立验链（走 {@code (tenant_id, id)} 索引），不传则兼容全租户验链；limit&gt;0 只校最近 N 条。 */
	@cn.dev33.satoken.annotation.SaCheckPermission("sys:oper-log:verify")
	@GetMapping("/verify")
	public R<java.util.Map<String, Object>> verify(@RequestParam(required = false) Integer limit,
												   @RequestParam(required = false) String tenantId) {
		com.mugsun.boot.tenant.TenantContext.requirePlatformSuperAdmin();
		if (tenantId != null && !tenantId.isBlank()) {
			return R.data(operationLogService.verifyTenant(tenantId, limit));
		}
		return R.data(operationLogService.verify(limit));
	}

	/**
	 * 审计日志流式导出（Keyset Seek 游标分批直写 UTF-8 CSV，支持单次最高 100,000 行恒定内存防 OOM）。
	 */
	@GetMapping("/export")
	@cn.dev33.satoken.annotation.SaCheckPermission("sys:oper-log:list")
	public void export(jakarta.servlet.http.HttpServletResponse response,
					   @RequestParam(defaultValue = "100000") long maxRows,
					   @RequestParam(required = false) Integer status) {
		long cap = Math.min(Math.max(maxRows, 1L), 100_000L);
		response.setContentType("text/csv;charset=UTF-8");
		response.setHeader("Content-Disposition", "attachment; filename=\"oper-logs.csv\"");
		try (java.io.BufferedWriter writer = new java.io.BufferedWriter(
			new java.io.OutputStreamWriter(response.getOutputStream(), java.nio.charset.StandardCharsets.UTF_8), 65536)) {
			writer.write("\uFEFFid,title,method,requestMethod,requestUri,operator,ip,duration,status,createTime\n");
			Long lastId = null;
			long written = 0;
			final long batchSize = PageBounds.DEFAULT_MAX_SIZE;
			while (written < cap) {
				long take = Math.min(batchSize, cap - written);
				QueryWrapper q = QueryWrapper.create().orderBy("id", false);
				if (status != null) {
					q.and("status = ?", status);
				}
				if (lastId != null) {
					q.lt("id", lastId);
				}
				Page<SysOperLog> chunk = operLogMapper.paginate(PageBounds.num(1), PageBounds.size(take), cap, q);
				java.util.List<SysOperLog> rows = chunk == null || chunk.getRecords() == null
					? java.util.List.of() : chunk.getRecords();
				if (rows.isEmpty()) {
					break;
				}
				for (SysOperLog r : rows) {
					writer.write(csvCell(r.getId()));
					writer.write(',');
					writer.write(csvCell(r.getTitle()));
					writer.write(',');
					writer.write(csvCell(r.getMethod()));
					writer.write(',');
					writer.write(csvCell(r.getRequestMethod()));
					writer.write(',');
					writer.write(csvCell(r.getRequestUri()));
					writer.write(',');
					writer.write(csvCell(r.getOperator()));
					writer.write(',');
					writer.write(csvCell(r.getIp()));
					writer.write(',');
					writer.write(csvCell(r.getDuration()));
					writer.write(',');
					writer.write(csvCell(r.getStatus()));
					writer.write(',');
					writer.write(csvCell(r.getCreateTime()));
					writer.write('\n');
					written++;
				}
				lastId = rows.get(rows.size() - 1).getId();
				if (rows.size() < take) {
					break;
				}
			}
			writer.flush();
		} catch (java.io.IOException e) {
			throw new com.mugsun.core.tool.exception.ServiceException("日志导出失败：" + e.getMessage());
		}
	}

	private static String csvCell(Object val) {
		if (val == null) {
			return "";
		}
		String s = String.valueOf(val);
		if (!s.isEmpty() && ("=+-@\t\r".indexOf(s.charAt(0)) >= 0)) {
			s = "'" + s;
		}
		if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0) {
			return '"' + s.replace("\"", "\"\"") + '"';
		}
		return s;
	}
}
