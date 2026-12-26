package com.mugsun.boot.system.service;

import com.mugsun.boot.security.spi.ApiKeyVerifyPort;
import com.mugsun.boot.system.entity.SysApiKey;
import com.mugsun.boot.system.mapper.SysApiKeyMapper;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.tenant.TenantValidator;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.stereotype.Service;
import org.springframework.util.AntPathMatcher;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * {@link ApiKeyVerifyPort} 的本地实现：按 AK 查库、恒定时间比对 SK、校验启用态/过期/路径白名单/租户可用性。
 */
@Service
public class LocalApiKeyVerifyPort implements ApiKeyVerifyPort {

	private static final AntPathMatcher PATHS = new AntPathMatcher();

	private final SysApiKeyMapper apiKeyMapper;
	private final TenantValidator tenantValidator;

	public LocalApiKeyVerifyPort(SysApiKeyMapper apiKeyMapper, TenantValidator tenantValidator) {
		this.apiKeyMapper = apiKeyMapper;
		this.tenantValidator = tenantValidator;
	}

	@Override
	public VerifyOutcome verify(String accessKey, String secretKey, String requestPath) {
		if (accessKey == null || accessKey.isBlank() || secretKey == null || secretKey.isBlank()) {
			return VerifyOutcome.unauthorized("Missing API key credentials");
		}
		String ak = accessKey.trim();
		SysApiKey key = TenantContext.ignore(() ->
			apiKeyMapper.selectOneByQuery(QueryWrapper.create().eq("access_key", ak)));
		if (key == null || key.getSecretKey() == null) {
			return VerifyOutcome.unauthorized("Invalid API key");
		}
		if (!MessageDigest.isEqual(
			secretKey.getBytes(StandardCharsets.UTF_8),
			key.getSecretKey().getBytes(StandardCharsets.UTF_8))) {
			return VerifyOutcome.unauthorized("Invalid API secret");
		}
		if (!Integer.valueOf(1).equals(key.getStatus())) {
			return VerifyOutcome.unauthorized("API key disabled");
		}
		if (key.getExpireTime() != null && !key.getExpireTime().isAfter(LocalDateTime.now())) {
			return VerifyOutcome.unauthorized("API key expired");
		}
		if (!pathAllowed(key.getApiPath(), requestPath)) {
			return VerifyOutcome.forbidden("API key path not permitted");
		}
		String tenantId = key.getTenantId();
		if (tenantId == null || tenantId.isBlank()) {
			return VerifyOutcome.forbidden("API key missing tenant binding");
		}
		if (tenantValidator != null) {
			String tenantReason = tenantValidator.validate(tenantId);
			if (tenantReason != null) {
				return VerifyOutcome.forbidden("Tenant unavailable");
			}
		}
		return VerifyOutcome.ok(new VerifiedApiKey(ak, tenantId, parseScopes(key.getScope()), key.getApiPath()));
	}

	private static boolean pathAllowed(String apiPath, String requestPath) {
		if (apiPath == null || apiPath.isBlank() || "/**".equals(apiPath.trim())) {
			return true;
		}
		if (requestPath == null || requestPath.isBlank()) {
			return false;
		}
		String path = requestPath.trim();
		for (String allowed : apiPath.split(",")) {
			String candidate = allowed.trim();
			if (!candidate.isEmpty() && PATHS.match(candidate, path)) {
				return true;
			}
		}
		return false;
	}

	private static Set<String> parseScopes(String raw) {
		if (raw == null || raw.isBlank()) {
			return Set.of();
		}
		return Arrays.stream(raw.replace(' ', ',').split(","))
			.map(String::trim)
			.filter(s -> !s.isEmpty())
			.collect(Collectors.toCollection(LinkedHashSet::new));
	}
}
