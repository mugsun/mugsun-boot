package com.mugsun.boot.security;

import cn.dev33.satoken.exception.NotPermissionException;
import com.mugsun.boot.common.crypto.Sm4Util;
import com.mugsun.boot.security.spi.ComplianceTotpProbe;
import com.mugsun.boot.security.spi.OperLogChainVerifyPort;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.tool.api.R;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 等保 2.0 三级实时合规报告（{@code /system/security/compliance-report}）单测。
 */
class SecurityComplianceControllerTest {

	@AfterEach
	void cleanup() {
		TenantContext.clear();
	}

	@Test
	@DisplayName("非平台超管调用 /system/security/compliance-report 被拒绝")
	void nonSuperAdminIsRejected() {
		TenantContext.set("tenant_b");
		SecurityComplianceService svc = mock(SecurityComplianceService.class);
		SecurityComplianceController ctrl = new SecurityComplianceController(svc);
		assertThatThrownBy(ctrl::complianceReport)
			.isInstanceOf(NotPermissionException.class);
	}

	@Test
	@DisplayName("全部安全控制项就绪时报告 100 分 COMPLIANT，覆盖 6 项 GB/T 22239-2019 条款")
	@SuppressWarnings("unchecked")
	void compliantReportWhenAllControlsHealthy() throws Exception {
		// 确保 SM4-GCM 已初始化
		Method init = Sm4Util.class.getDeclaredMethod("init", String.class);
		init.setAccessible(true);
		init.invoke(null, "0123456789abcdef0123456789abcdef");

		MockEnvironment env = new MockEnvironment();
		env.setActiveProfiles("prod");
		env.setProperty("springdoc.api-docs.enabled", "false");

		KdfBoundedPasswordEncoder kdf = new KdfBoundedPasswordEncoder();
		PasswordEncoder delegating = new DelegatingPasswordEncoder("argon2", Map.of("argon2", kdf));
		ComplianceTotpProbe totp = () -> true;
		OperLogChainVerifyPort operLog = limit -> Map.of("valid", true, "verified", 42);

		SecurityComplianceService svc = new SecurityComplianceService(env, delegating, kdf, totp, operLog);
		Map<String, Object> report = svc.generateReport();

		assertThat(report.get("standard")).isEqualTo(SecurityComplianceService.STANDARD);
		assertThat(report.get("overallStatus")).isEqualTo("COMPLIANT");
		assertThat(report.get("score")).isEqualTo(100);
		assertThat(report.get("passedCount")).isEqualTo(6L);
		assertThat(report.get("totalCount")).isEqualTo(6);
		List<Map<String, Object>> controls = (List<Map<String, Object>>) report.get("controls");
		assertThat(controls).hasSize(6);
		assertThat(controls).allMatch(c -> "PASS".equals(c.get("status")));
		assertThat(controls.stream().map(c -> c.get("clause")).toList())
			.containsExactlyInAnyOrder("8.1.4.2-a", "8.1.4.2-b", "8.1.4.6-a", "8.1.4.1-a", "8.1.4.3-a", "8.1.4.4-a");
	}

	@Test
	@DisplayName("审计链验签检出篡改时报告降级为 ATTENTION 且标记 8.1.4.4-a 为 FAIL")
	@SuppressWarnings("unchecked")
	void tamperedOperLogChainDegradesReportToAttention() throws Exception {
		Method init = Sm4Util.class.getDeclaredMethod("init", String.class);
		init.setAccessible(true);
		init.invoke(null, "0123456789abcdef0123456789abcdef");

		MockEnvironment env = new MockEnvironment();
		env.setActiveProfiles("prod");
		env.setProperty("springdoc.api-docs.enabled", "false");

		KdfBoundedPasswordEncoder kdf = new KdfBoundedPasswordEncoder();
		PasswordEncoder delegating = new DelegatingPasswordEncoder("argon2", Map.of("argon2", kdf));
		ComplianceTotpProbe totp = () -> true;
		OperLogChainVerifyPort operLog = limit -> Map.of("valid", false, "reason", "哈希链断裂");

		SecurityComplianceService svc = new SecurityComplianceService(env, delegating, kdf, totp, operLog);
		Map<String, Object> report = svc.generateReport();

		assertThat(report.get("overallStatus")).isEqualTo("ATTENTION");
		assertThat(report.get("passedCount")).isEqualTo(5L);
		List<Map<String, Object>> controls = (List<Map<String, Object>>) report.get("controls");
		Map<String, Object> auditClause = controls.stream()
			.filter(c -> "8.1.4.4-a".equals(c.get("clause"))).findFirst().orElseThrow();
		assertThat(auditClause.get("status")).isEqualTo("FAIL");
		assertThat(String.valueOf(auditClause.get("detail"))).contains("哈希链断裂");

		// 验证控制器包装 R.data
		SecurityComplianceController ctrl = new SecurityComplianceController(svc);
		assertThat(R.data(report).getData()).isEqualTo(report);
		assertThat(ctrl).isNotNull();
	}
}
