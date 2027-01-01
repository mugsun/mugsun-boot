package com.mugsun.boot.log.controller;

import com.mugsun.boot.common.mask.ContactMask;

import cn.dev33.satoken.annotation.SaCheckLogin;
import com.mugsun.boot.auth.spi.LoginLockPort;
import com.mugsun.boot.common.repeat.RepeatSubmit;
import com.mugsun.boot.common.web.PageBounds;
import com.mugsun.core.datasource.ReadOnly;
import com.mugsun.boot.log.OperationLog;
import com.mugsun.boot.log.entity.SysLoginLog;
import com.mugsun.boot.log.mapper.SysLoginLogMapper;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import com.mugsun.boot.tenant.TenantContext;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 登录日志查询（含账号解锁入口：清除登录失败锁定）
 */
@RestController
@RequestMapping("/system/login-log")
@SaCheckLogin
public class SysLoginLogController {

	private static final Set<String> GRANT_TYPES = Set.of("password", "sms", "social", "refresh_token", "captcha");

	private final SysLoginLogMapper loginLogMapper;
	private final LoginLockPort loginLockService;

	public SysLoginLogController(SysLoginLogMapper loginLogMapper, LoginLockPort loginLockService) {
		this.loginLogMapper = loginLogMapper;
		this.loginLockService = loginLockService;
	}

	private List<String> lockKeys(SysLoginLog row) {
		if (row.getLockKeyHash() != null && !row.getLockKeyHash().isBlank()) {
			return List.of(row.getLockKeyHash());
		}
		return List.of(loginLockService.keyOf(row.getTenantId(), row.getUsername()),
			loginLockService.keyOf("phone", row.getUsername()));
	}

	private void mark(SysLoginLog row, Set<String> locked) {
		row.setLocked(lockKeys(row).stream().anyMatch(locked::contains));
		// 兼容早期写入的登录记录。
		if (ContactMask.phoneLike(row.getUsername())) {
			row.setUsername(ContactMask.phone(row.getUsername()));
		}
	}

	@GetMapping("/page")
	@ReadOnly
	@cn.dev33.satoken.annotation.SaCheckPermission("sys:login-log:list")
	public R<Page<SysLoginLog>> page(@RequestParam(defaultValue = "1") long pageNum,
									 @RequestParam(defaultValue = "10") long pageSize,
									 @RequestParam(required = false) String username,
									 @RequestParam(required = false) String ip,
									 @RequestParam(required = false) Integer status,
									 @RequestParam(required = false) String grantType,
									 @RequestParam(required = false) Boolean exact) {
		if (grantType != null && !grantType.isBlank()) {
			if (!GRANT_TYPES.contains(grantType.trim())) {
				throw new ServiceException("登录方式请选择密码、短信、社交或刷新令牌");
			}
		}
		java.util.function.Supplier<QueryWrapper> qSup = () -> {
			QueryWrapper q = QueryWrapper.create();
			if (username != null && !username.isBlank()) {
				if (Boolean.TRUE.equals(exact)) {
					q.eq("username", username.trim());
				} else {
					q.like("username", PageBounds.escapeLike(username.trim()));
				}
			}
			if (ip != null && !ip.isBlank()) {
				q.like("ip", PageBounds.escapeLike(ip.trim()));
			}
			if (status != null) {
				q.and("status = ?", status);
			}
			if (grantType != null && !grantType.isBlank()) {
				q.eq("grant_type", grantType.trim());
			}
			return q;
		};
		String filterKey = String.join("|",
			username == null ? "" : username.trim(),
			ip == null ? "" : ip.trim(),
			status == null ? "" : String.valueOf(status),
			grantType == null ? "" : grantType.trim(),
			String.valueOf(Boolean.TRUE.equals(exact)));
		// 平台超管看全平台留痕（ignore）；其余租户仅见本租户登录日志（tenant_id 列自动过滤）
		long safeNum = PageBounds.num(pageNum);
		long safeSize = PageBounds.size(pageSize);
		boolean superAdmin = TenantContext.isPlatformSuperAdmin();
		String tenantKey = superAdmin ? "ALL_PLATFORM" : TenantContext.current();
		Page<SysLoginLog> page = superAdmin
			? TenantContext.ignore(() -> com.mugsun.boot.common.web.HighVolumePageHelper.paginateByIdDesc(
				loginLogMapper, "sys_login_log", tenantKey, filterKey, safeNum, safeSize, qSup, SysLoginLog::getId))
			: com.mugsun.boot.common.web.HighVolumePageHelper.paginateByIdDesc(
				loginLogMapper, "sys_login_log", tenantKey, filterKey, safeNum, safeSize, qSup, SysLoginLog::getId);
		// 批量一次查询当前页全部锁键（账号密码锁 + 短信 phone 锁），消除 2N 次 Redis 往返
		List<SysLoginLog> records = page.getRecords();
		if (records != null && !records.isEmpty()) {
			Set<String> keys = new LinkedHashSet<>(records.size() * 2);
			for (SysLoginLog row : records) {
				keys.addAll(lockKeys(row));
			}
			Set<String> locked = loginLockService.findLockedKeys(keys);
			for (SysLoginLog row : records) {
				mark(row, locked);
			}
		}
		return R.data(page);
	}

	@GetMapping("/detail")
	@ReadOnly
	@cn.dev33.satoken.annotation.SaCheckPermission("sys:login-log:list")
	public R<SysLoginLog> detail(@RequestParam(required = false) Long id) {
		if (id == null) {
			throw new ServiceException("请从列表中选择一条认证记录后再查看");
		}
		SysLoginLog row = TenantContext.isPlatformSuperAdmin()
			? TenantContext.ignore(() -> loginLogMapper.selectOneById(id))
			: loginLogMapper.selectOneById(id);
		if (row == null) {
			throw new ServiceException("认证记录不存在，或属于其他租户，请刷新列表后重试");
		}
		mark(row, loginLockService.findLockedKeys(lockKeys(row)));
		return R.data(row);
	}

	/**
	 * 解锁账号：按日志行的 租户+账号 维度清除登录失败计数与锁定标记。
	 * 同步清 phone 维度键——短信登录锁键为 phone:手机号，与账号密码锁键（租户:账号）是两个维度。
	 */
	@PostMapping("/unlock")
	@cn.dev33.satoken.annotation.SaCheckPermission("sys:login-log:unlock")
	@RepeatSubmit
	@OperationLog("解锁账号")
	public R<Void> unlock(@RequestBody Map<String, Long> body) {
		Long id = body.get("id");
		if (id == null) {
			throw new ServiceException("请选择要解锁的登录记录");
		}
		// 行读取与列表同口径：超管跨租户，其余仅本租户（Flex 租户条件自动过滤，越界即 null）
		SysLoginLog row = TenantContext.isPlatformSuperAdmin()
			? TenantContext.ignore(() -> loginLogMapper.selectOneById(id))
			: loginLogMapper.selectOneById(id);
		if (row == null) {
			throw new ServiceException("这条认证记录不存在，或属于其他租户。请刷新列表后再解锁");
		}
		lockKeys(row).forEach(loginLockService::clear);
		return R.success("解锁成功");
	}
}
