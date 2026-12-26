package com.mugsun.boot.ai.mcp;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.mugsun.boot.ai.AiModuleService;
import com.mugsun.boot.common.constant.TenantConstants;
import com.mugsun.boot.oauth.spi.OAuthTokenResolvePort;
import com.mugsun.boot.security.spi.ApiKeyVerifyPort;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.tenant.TenantValidator;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 双向 MCP Server（{@code /api/mcp}）认证、作用域、租户隔离与 Bucket4j 限流过滤器：
 * <ul>
 *   <li>支持 {@code X-API-Key} + {@code X-API-Secret}（或 {@code Authorization: ApiKey ak:sk}）与 OAuth2 {@code Authorization: Bearer <token>}；</li>
 *   <li>未认证/凭证无效 → 401；缺少 {@code ai:mcp:invoke} 作用域、租户异常或 {@code X-Tenant-Id} 跨租户伪造 → 403；</li>
 *   <li>按调用主体独立 Bucket4j 令牌桶限流（默认每分钟 60 次），超限 → 429 + {@code Retry-After}；</li>
 *   <li>严格写入并 {@code finally} 清理 {@link TenantContext}，防止线程复用污染。</li>
 * </ul>
 * <p>独立于 Spring AI MCP 自动装配（该自动装配由 Maven Enforcer 禁用，{@code /sse}/{@code /mcp} 保持 404）。
 */
public class McpAuthFilter extends OncePerRequestFilter {

	private static final int MAX_BUCKETS = 4096;
	private static final Duration BUCKET_EXPIRE_AFTER_ACCESS = Duration.ofMinutes(10);

	private final AiModuleService aiModuleService;
	private final ApiKeyVerifyPort apiKeyVerifyPort;
	private final OAuthTokenResolvePort oauthTokenResolvePort;
	private final TenantValidator tenantValidator;
	private final ObjectMapper objectMapper;
	private final long rateLimitPerMinute;
	private final Cache<String, Bucket> buckets = Caffeine.newBuilder()
		.maximumSize(MAX_BUCKETS)
		.expireAfterAccess(BUCKET_EXPIRE_AFTER_ACCESS)
		.build();

	public McpAuthFilter(AiModuleService aiModuleService,
						 ApiKeyVerifyPort apiKeyVerifyPort,
						 OAuthTokenResolvePort oauthTokenResolvePort,
						 TenantValidator tenantValidator,
						 ObjectMapper objectMapper,
						 long rateLimitPerMinute) {
		this.aiModuleService = aiModuleService;
		this.apiKeyVerifyPort = apiKeyVerifyPort;
		this.oauthTokenResolvePort = oauthTokenResolvePort;
		this.tenantValidator = tenantValidator;
		this.objectMapper = objectMapper;
		this.rateLimitPerMinute = Math.max(1L, rateLimitPerMinute);
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		if (aiModuleService != null && !aiModuleService.isEnabled()) {
			writeJsonRpcError(response, HttpServletResponse.SC_NOT_FOUND, -32004, "AI module disabled");
			return;
		}
		AuthResult auth = authenticate(request);
		if (!auth.ok()) {
			writeJsonRpcError(response, auth.httpStatus(), auth.rpcCode(), auth.message());
			return;
		}
		McpPrincipal principal = auth.principal();
		if (!principal.hasScope(McpPrincipal.REQUIRED_SCOPE)) {
			writeJsonRpcError(response, HttpServletResponse.SC_FORBIDDEN, -32003,
				"Missing required scope: " + McpPrincipal.REQUIRED_SCOPE);
			return;
		}
		if (principal.tenantId() == null || principal.tenantId().isBlank()) {
			writeJsonRpcError(response, HttpServletResponse.SC_FORBIDDEN, -32003, "Credential has no tenant binding");
			return;
		}
		String requestedTenant = request.getHeader(TenantConstants.TENANT_HEADER);
		if (requestedTenant != null && !requestedTenant.isBlank()
			&& !principal.tenantId().equals(requestedTenant.trim())) {
			writeJsonRpcError(response, HttpServletResponse.SC_FORBIDDEN, -32003,
				"Cross-tenant access denied");
			return;
		}
		// API Key 与 OAuth2 双路径统一强校验：租户可用性 + SaaS 套餐 AI/MCP 模块授权
		if (tenantValidator != null) {
			String tenantReason = tenantValidator.validate(principal.tenantId());
			if (tenantReason == null) {
				tenantReason = tenantValidator.validateForPath(principal.tenantId(), "/api/mcp");
			}
			if (tenantReason != null) {
				writeJsonRpcError(response, HttpServletResponse.SC_FORBIDDEN, -32003, tenantReason);
				return;
			}
		}
		if (!tryConsume(principal.principalId())) {
			response.setHeader("Retry-After", "60");
			writeJsonRpcError(response, 429, -32029, "Rate limit exceeded");
			return;
		}
		request.setAttribute(McpPrincipal.ATTR, principal);
		TenantContext.set(principal.tenantId());
		try {
			chain.doFilter(request, response);
		} finally {
			TenantContext.clear();
		}
	}

	private AuthResult authenticate(HttpServletRequest request) {
		String headerAk = request.getHeader("X-API-Key");
		String headerSk = request.getHeader("X-API-Secret");
		String authHeader = request.getHeader("Authorization");

		if (headerAk != null && !headerAk.isBlank()) {
			return authenticateApiKey(headerAk.trim(), headerSk, request.getRequestURI());
		}
		if (authHeader != null && authHeader.regionMatches(true, 0, "ApiKey ", 0, 7)) {
			String raw = authHeader.substring(7).trim();
			int sep = raw.indexOf(':');
			if (sep <= 0 || sep >= raw.length() - 1) {
				return AuthResult.fail(HttpServletResponse.SC_UNAUTHORIZED, -32001, "Malformed ApiKey credential");
			}
			return authenticateApiKey(raw.substring(0, sep).trim(), raw.substring(sep + 1).trim(), request.getRequestURI());
		}
		if (authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
			String token = authHeader.substring(7).trim();
			return authenticateOAuth(token);
		}
		return AuthResult.fail(HttpServletResponse.SC_UNAUTHORIZED, -32001, "Authentication required");
	}

	private AuthResult authenticateApiKey(String ak, String sk, String path) {
		if (apiKeyVerifyPort == null) {
			return AuthResult.fail(HttpServletResponse.SC_UNAUTHORIZED, -32001, "API key verifier unavailable");
		}
		ApiKeyVerifyPort.VerifyOutcome outcome = apiKeyVerifyPort.verify(ak, sk, path);
		if (outcome == null || !outcome.valid() || outcome.key() == null) {
			if (outcome != null && outcome.forbidden()) {
				return AuthResult.fail(HttpServletResponse.SC_FORBIDDEN, -32003,
					outcome.reason() == null ? "Forbidden" : outcome.reason());
			}
			return AuthResult.fail(HttpServletResponse.SC_UNAUTHORIZED, -32001,
				outcome == null || outcome.reason() == null ? "Unauthorized" : outcome.reason());
		}
		ApiKeyVerifyPort.VerifiedApiKey k = outcome.key();
		return AuthResult.success(new McpPrincipal("apikey:" + k.accessKey(), "api_key", k.tenantId(), k.scopes()));
	}

	private AuthResult authenticateOAuth(String token) {
		if (oauthTokenResolvePort == null || token == null || token.isBlank()) {
			return AuthResult.fail(HttpServletResponse.SC_UNAUTHORIZED, -32001, "Invalid bearer token");
		}
		OAuthTokenResolvePort.TokenInfo info = oauthTokenResolvePort.resolveToken(token);
		if (info == null) {
			return AuthResult.fail(HttpServletResponse.SC_UNAUTHORIZED, -32001, "Invalid or expired bearer token");
		}
		return AuthResult.success(new McpPrincipal("oauth:" + info.clientId(), "oauth2", info.tenantId(), info.scopes()));
	}

	private boolean tryConsume(String key) {
		Bucket bucket = buckets.get(key, k -> Bucket.builder()
			.addLimit(Bandwidth.builder()
				.capacity(rateLimitPerMinute)
				.refillGreedy(rateLimitPerMinute, Duration.ofMinutes(1))
				.build())
			.build());
		return bucket.tryConsume(1);
	}

	private void writeJsonRpcError(HttpServletResponse response, int httpStatus, int rpcCode, String message)
			throws IOException {
		response.setStatus(httpStatus);
		response.setContentType(MediaType.APPLICATION_JSON_VALUE);
		response.setCharacterEncoding(StandardCharsets.UTF_8.name());
		Map<String, Object> err = new LinkedHashMap<>();
		err.put("code", rpcCode);
		err.put("message", message);
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("jsonrpc", "2.0");
		body.put("id", null);
		body.put("error", err);
		response.getWriter().write(objectMapper.writeValueAsString(body));
	}

	private record AuthResult(boolean ok, int httpStatus, int rpcCode, String message, McpPrincipal principal) {
		static AuthResult success(McpPrincipal principal) {
			return new AuthResult(true, 200, 0, null, principal);
		}

		static AuthResult fail(int httpStatus, int rpcCode, String message) {
			return new AuthResult(false, httpStatus, rpcCode, message, null);
		}
	}
}
