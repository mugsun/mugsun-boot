package com.mugsun.boot.ratelimit.controller;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.annotation.SaCheckPermission;
import com.mugsun.boot.common.repeat.RepeatSubmit;
import com.mugsun.core.datasource.ReadOnly;
import com.mugsun.boot.ratelimit.RateLimitConstants;
import com.mugsun.boot.ratelimit.entity.SysRateLimit;
import com.mugsun.boot.ratelimit.entity.SysRateLimitLog;
import com.mugsun.boot.ratelimit.service.RateLimitLogService;
import com.mugsun.boot.ratelimit.service.RateLimitService;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.paginate.Page;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 动态限流规则与触发日志管理（平台超管专属）。
 */
@RestController
@RequestMapping("/system/rate-limit")
@SaCheckLogin
public class RateLimitController {

	private final RateLimitService rateLimitService;
	private final RateLimitLogService logService;

	public RateLimitController(RateLimitService rateLimitService, RateLimitLogService logService) {
		this.rateLimitService = rateLimitService;
		this.logService = logService;
	}

	@SaCheckPermission("sys:rate-limit:list")
	@GetMapping("/page")
	public R<Page<SysRateLimit>> page(@RequestParam(defaultValue = "1") long pageNum,
									  @RequestParam(defaultValue = "20") long pageSize,
									  @RequestParam(required = false) String name,
									  @RequestParam(required = false) String pathPattern,
									  @RequestParam(required = false) Integer status) {
		assertPlatform();
		return R.data(rateLimitService.page(pageNum, pageSize, name, pathPattern, status));
	}

	@SaCheckPermission("sys:rate-limit:list")
	@GetMapping("/detail")
	public R<SysRateLimit> detail(@RequestParam(required = false) Long id) {
		assertPlatform();
		return R.data(rateLimitService.detail(id));
	}

	@SaCheckPermission("sys:rate-limit:save")
	@PostMapping("/submit")
	@RepeatSubmit(message = "请勿重复保存限流规则")
	public R<Void> submit(@RequestBody SysRateLimit rule) {
		assertPlatform();
		rateLimitService.submit(rule);
		return R.success("限流规则已保存并即时生效");
	}

	@SaCheckPermission("sys:rate-limit:edit")
	@PostMapping("/enable/{id}")
	@RepeatSubmit(message = "请勿重复操作")
	public R<Void> enable(@PathVariable Long id) {
		assertPlatform();
		rateLimitService.setStatus(id, RateLimitConstants.STATUS_ENABLE);
		return R.success("限流规则已启用");
	}

	@SaCheckPermission("sys:rate-limit:edit")
	@PostMapping("/disable/{id}")
	@RepeatSubmit(message = "请勿重复操作")
	public R<Void> disable(@PathVariable Long id) {
		assertPlatform();
		rateLimitService.setStatus(id, RateLimitConstants.STATUS_DISABLE);
		return R.success("限流规则已停用");
	}

	@SaCheckPermission("sys:rate-limit:remove")
	@PostMapping("/remove")
	@RepeatSubmit(message = "请勿重复删除限流规则")
	public R<Void> remove(@RequestBody List<Long> ids) {
		assertPlatform();
		rateLimitService.remove(ids);
		return R.success("限流规则已删除");
	}

	@SaCheckPermission("sys:rate-limit:list")
	@GetMapping("/log/page")
	@ReadOnly
	public R<Page<SysRateLimitLog>> logPage(@RequestParam(defaultValue = "1") long pageNum,
											@RequestParam(defaultValue = "20") long pageSize,
											@RequestParam(required = false) String ruleCode,
											@RequestParam(required = false) String requestPath,
											@RequestParam(required = false) String clientIp) {
		assertPlatform();
		return R.data(logService.page(pageNum, pageSize, ruleCode, requestPath, clientIp));
	}

	@SaCheckPermission("sys:rate-limit:remove")
	@PostMapping("/log/clear")
	@RepeatSubmit(message = "请勿重复清空日志")
	public R<Void> clearLogs() {
		assertPlatform();
		logService.clear();
		return R.success("限流触发日志已清空");
	}

	private void assertPlatform() {
		if (!TenantContext.isPlatformSuperAdmin()) {
			throw new ServiceException("只有平台超级管理员才能管理动态限流规则");
		}
	}
}
