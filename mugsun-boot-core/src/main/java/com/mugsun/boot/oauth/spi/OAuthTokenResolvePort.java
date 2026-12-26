package com.mugsun.boot.oauth.spi;

import java.util.Set;

/**
 * OAuth2 访问令牌解析端口（SPI）：供跨模块（如 {@code mugsun-boot-ai} 的 {@code McpAuthFilter}）
 * 校验不透明 Bearer 令牌并提取租户与作用域，避免直接依赖 {@code OAuthService} 实现。
 */
public interface OAuthTokenResolvePort {

	/** 解析访问令牌；无效或已过期返回 {@code null} */
	TokenInfo resolveToken(String token);

	/** 访问令牌主体元数据 */
	record TokenInfo(String clientId, String tenantId, Set<String> scopes) {
	}
}
