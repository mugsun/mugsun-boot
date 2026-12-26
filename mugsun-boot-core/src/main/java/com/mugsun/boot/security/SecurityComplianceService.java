package com.mugsun.boot.security;

import com.mugsun.boot.common.crypto.Sm4Util;
import com.mugsun.boot.config.DeployProfiles;
import com.mugsun.boot.security.spi.ComplianceTotpProbe;
import com.mugsun.boot.security.spi.OperLogChainVerifyPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 等保 2.0 三级（GB/T 22239-2019 / MLPS 2.0 L3）实时合规自检报告服务：
 * 采集运行态 {@code ProdHardeningGuard}、Argon2id 密码编码器、SM4-GCM 认证加密、RFC 6238 TOTP MFA、
 * {@link OutboundUrlValidator} 出站 SSRF 防护与 {@code sys_oper_log} SM3/SM2 审计链验签状态。
 */
@Service
public class SecurityComplianceService {

	public static final String STANDARD = "GB/T 22239-2019 (MLPS 2.0 Level 3)";
	private static final int AUDIT_CHAIN_SAMPLE_LIMIT = 100;

	private final Environment environment;
	private final PasswordEncoder passwordEncoder;
	private final KdfBoundedPasswordEncoder kdfBoundedEncoder;
	private final ComplianceTotpProbe totpProbe;
	private final OperLogChainVerifyPort operLogChainVerifyPort;

	@Autowired
	public SecurityComplianceService(Environment environment,
									 ObjectProvider<PasswordEncoder> passwordEncoder,
									 ObjectProvider<KdfBoundedPasswordEncoder> kdfBoundedEncoder,
									 ObjectProvider<ComplianceTotpProbe> totpProbe,
									 ObjectProvider<OperLogChainVerifyPort> operLogChainVerifyPort) {
		this(environment,
			passwordEncoder == null ? null : passwordEncoder.getIfAvailable(),
			kdfBoundedEncoder == null ? null : kdfBoundedEncoder.getIfAvailable(),
			totpProbe == null ? null : totpProbe.getIfAvailable(),
			operLogChainVerifyPort == null ? null : operLogChainVerifyPort.getIfAvailable());
	}

	SecurityComplianceService(Environment environment,
							  PasswordEncoder passwordEncoder,
							  KdfBoundedPasswordEncoder kdfBoundedEncoder,
							  ComplianceTotpProbe totpProbe,
							  OperLogChainVerifyPort operLogChainVerifyPort) {
		this.environment = environment;
		this.passwordEncoder = passwordEncoder;
		this.kdfBoundedEncoder = kdfBoundedEncoder;
		this.totpProbe = totpProbe;
		this.operLogChainVerifyPort = operLogChainVerifyPort;
	}

	public Map<String, Object> generateReport() {
		List<Map<String, Object>> controls = new ArrayList<>();
		controls.add(checkPasswordKdf());
		controls.add(checkTotpMfa());
		controls.add(checkSm4Gcm());
		controls.add(checkOutboundSsrf());
		controls.add(checkProdHardening());
		controls.add(checkOperLogHashChain());

		int total = controls.size();
		long passed = controls.stream().filter(c -> "PASS".equals(c.get("status"))).count();
		int score = total == 0 ? 0 : (int) Math.round((passed * 100.0) / total);

		Map<String, Object> report = new LinkedHashMap<>();
		report.put("standard", STANDARD);
		report.put("generatedAt", Instant.now().toString());
		report.put("productionProfile", environment != null && DeployProfiles.isProduction(environment));
		report.put("overallStatus", passed == total ? "COMPLIANT" : "ATTENTION");
		report.put("passedCount", passed);
		report.put("totalCount", total);
		report.put("score", score);
		report.put("controls", controls);
		return report;
	}

	private Map<String, Object> checkPasswordKdf() {
		boolean active = kdfBoundedEncoder != null && passwordEncoder != null;
		boolean argon2Prefix = false;
		if (active) {
			try {
				String sample = passwordEncoder.encode("mlps-probe-check");
				argon2Prefix = sample != null && sample.startsWith("{argon2}");
			} catch (Exception ignored) {
				argon2Prefix = false;
			}
		}
		boolean pass = active && argon2Prefix;
		return control(
			"8.1.4.2-a",
			"身份鉴别 · 口令抗暴力破解存储",
			"KdfBoundedPasswordEncoder (Argon2id)",
			pass,
			pass ? "Argon2id 并发有界编码器已激活，新口令前缀 {argon2}，支持存量 BCrypt 透明升级"
				: "Argon2id 主口令编码器未就绪");
	}

	private Map<String, Object> checkTotpMfa() {
		boolean pass = totpProbe != null && totpProbe.isTotpActive();
		return control(
			"8.1.4.2-b",
			"身份鉴别 · 双因素认证 (MFA)",
			"TotpService (RFC 6238 + Argon2id Recovery Codes)",
			pass,
			pass ? "RFC 6238 TOTP 动态口令与一次性恢复码服务已启用"
				: "TOTP 双因素认证组件未装配");
	}

	private Map<String, Object> checkSm4Gcm() {
		boolean initialized = Sm4Util.isInitialized();
		long failures = Sm4Util.decryptFailures();
		boolean gcmActive = false;
		if (initialized) {
			try {
				String cipher = Sm4Util.encrypt("mlps-gcm-probe");
				gcmActive = cipher != null && cipher.startsWith(Sm4Util.GCM_PREFIX)
					&& "mlps-gcm-probe".equals(Sm4Util.decrypt(cipher));
			} catch (Exception ignored) {
				gcmActive = false;
			}
		}
		boolean pass = initialized && gcmActive;
		return control(
			"8.1.4.6-a",
			"数据保密性与完整性 · 国密认证加密",
			"Sm4Util (SM4-GCM AEAD + HMAC-SM3 Blind Index)",
			pass,
			pass
				? "SM4-GCM 认证加密已激活（gcm: AEAD 自检通过，历史解密失败拦截计数=" + failures + "）"
				: "SM4 字段加密主密钥尚未初始化或自检未通过");
	}

	private Map<String, Object> checkOutboundSsrf() {
		boolean blocked = false;
		try {
			OutboundUrlValidator.resolveSafe("http://169.254.169.254/latest/meta-data/");
		} catch (RuntimeException expected) {
			blocked = true;
		}
		return control(
			"8.1.4.1-a",
			"边界防护 · 服务端出站 SSRF 校验",
			"OutboundUrlValidator",
			blocked,
			blocked ? "云元数据与内网回环出站探测拦截器处于激活状态"
				: "出站 SSRF 校验未拦截云元数据探测");
	}

	private Map<String, Object> checkProdHardening() {
		boolean prod = environment != null && DeployProfiles.isProduction(environment);
		boolean apiDocsEnabled = environment != null
			&& Boolean.TRUE.equals(environment.getProperty("springdoc.api-docs.enabled", Boolean.class, false));
		boolean pass = !prod || !apiDocsEnabled;
		return control(
			"8.1.4.3-a",
			"安全计算环境 · 生产基线硬化与攻击面收敛",
			"ProdHardeningGuard",
			pass,
			"production=" + prod + ", springdoc.api-docs.enabled=" + apiDocsEnabled);
	}

	private Map<String, Object> checkOperLogHashChain() {
		if (operLogChainVerifyPort == null) {
			return control(
				"8.1.4.4-a",
				"安全审计 · 操作日志防篡改哈希链与国密签名",
				"OperationLogService (SM3 Chain + SM2 Signature)",
				false,
				"操作日志验签服务未装配");
		}
		try {
			Map<String, Object> verify = operLogChainVerifyPort.verifyChain(AUDIT_CHAIN_SAMPLE_LIMIT);
			boolean valid = verify != null && Boolean.TRUE.equals(verify.get("valid"));
			Object verifiedCount = verify == null ? 0 : verify.getOrDefault("verified", 0);
			return control(
				"8.1.4.4-a",
				"安全审计 · 操作日志防篡改哈希链与国密签名",
				"OperationLogService (SM3 Chain + SM2 Signature)",
				valid,
				valid ? "最近 " + verifiedCount + " 条审计记录 SM3 哈希链与 SM2 签名完整"
					: "检测到审计链异常：" + (verify == null ? "unknown" : verify.get("reason")));
		} catch (Exception e) {
			return control(
				"8.1.4.4-a",
				"安全审计 · 操作日志防篡改哈希链与国密签名",
				"OperationLogService (SM3 Chain + SM2 Signature)",
				false,
				"审计链校验异常：" + e.getMessage());
		}
	}

	private static Map<String, Object> control(String clause, String name, String component, boolean pass, String detail) {
		Map<String, Object> item = new LinkedHashMap<>();
		item.put("clause", clause);
		item.put("name", name);
		item.put("component", component);
		item.put("status", pass ? "PASS" : "FAIL");
		item.put("detail", detail);
		return item;
	}
}
