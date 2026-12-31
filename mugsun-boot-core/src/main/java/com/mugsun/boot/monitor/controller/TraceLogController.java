package com.mugsun.boot.monitor.controller;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.annotation.SaMode;
import com.mugsun.boot.common.constant.MonitorConstants;
import com.mugsun.boot.monitor.TraceLogService;
import com.mugsun.core.datasource.ReadOnly;
import com.mugsun.core.tool.api.R;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/system/log")
@SaCheckLogin
public class TraceLogController {

	private final TraceLogService service;

	public TraceLogController(TraceLogService service) {
		this.service = service;
	}

	@GetMapping("/trace/{traceId}")
	@SaCheckPermission(value = {MonitorConstants.PERM_API_LOG_LIST, MonitorConstants.PERM_ERROR_LOG_LIST},
		mode = SaMode.OR)
	@ReadOnly
	public R<TraceLogService.Timeline> trace(@PathVariable String traceId) {
		return R.data(service.timeline(traceId));
	}
}
