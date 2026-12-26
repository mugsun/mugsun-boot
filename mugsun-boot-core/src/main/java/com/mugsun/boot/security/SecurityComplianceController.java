package com.mugsun.boot.security;

import cn.dev33.satoken.annotation.SaCheckLogin;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.web.jackson.MugsunView;
import com.mugsun.core.web.jackson.Views;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 平台安全与等保 2.0 三级实时合规自检接口（仅平台超管可访问，受 {@code TenantPackageModules} 双重门控）。
 */
@RestController
@RequestMapping("/system/security")
@SaCheckLogin
public class SecurityComplianceController {

	private final SecurityComplianceService complianceService;

	public SecurityComplianceController(SecurityComplianceService complianceService) {
		this.complianceService = complianceService;
	}

	@GetMapping("/compliance-report")
	@MugsunView(Views.SuperAdmin.class)
	public R<Map<String, Object>> complianceReport() {
		TenantContext.requirePlatformSuperAdmin();
		return R.data(complianceService.generateReport());
	}
}
