package com.mugsun.boot.ai.mcp;

import com.mugsun.boot.ai.AiModuleService;
import com.mugsun.boot.oauth.spi.OAuthTokenResolvePort;
import com.mugsun.boot.security.spi.ApiKeyVerifyPort;
import com.mugsun.boot.tenant.TenantValidator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import tools.jackson.databind.ObjectMapper;

/**
 * 注册 {@link McpAuthFilter} 仅拦截 {@code /api/mcp} 与 {@code /api/mcp/*}。
 */
@Configuration
public class McpServerConfig {

	@Bean
	public FilterRegistrationBean<McpAuthFilter> mcpAuthFilterRegistration(
			ObjectProvider<AiModuleService> aiModuleService,
			ObjectProvider<ApiKeyVerifyPort> apiKeyVerifyPort,
			ObjectProvider<OAuthTokenResolvePort> oauthTokenResolvePort,
			ObjectProvider<TenantValidator> tenantValidator,
			com.mugsun.boot.ratelimit.RedisRateLimiter rateLimiter,
			ObjectMapper objectMapper,
			@Value("${mugsun.ai.mcp.rate-limit-per-minute:60}") long rateLimitPerMinute) {
		McpAuthFilter filter = new McpAuthFilter(
			aiModuleService.getIfAvailable(),
			apiKeyVerifyPort.getIfAvailable(),
			oauthTokenResolvePort.getIfAvailable(),
			tenantValidator.getIfAvailable(),
			objectMapper,
			rateLimitPerMinute, rateLimiter);
		FilterRegistrationBean<McpAuthFilter> reg = new FilterRegistrationBean<>(filter);
		reg.addUrlPatterns("/api/mcp", "/api/mcp/*");
		reg.setOrder(Ordered.HIGHEST_PRECEDENCE + 50);
		reg.setName("mugsunMcpAuthFilter");
		return reg;
	}
}
