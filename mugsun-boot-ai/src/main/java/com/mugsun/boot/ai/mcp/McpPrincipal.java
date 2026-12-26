package com.mugsun.boot.ai.mcp;

import java.util.Set;

/**
 * 已通过 {@link McpAuthFilter} 认证的 MCP 调用主体（API Key 或 OAuth2 Bearer），
 * 绑定明确租户与授权范围。
 */
public record McpPrincipal(String principalId, String authType, String tenantId, Set<String> scopes) {

	public static final String ATTR = McpPrincipal.class.getName();
	public static final String REQUIRED_SCOPE = "ai:mcp:invoke";

	public boolean hasScope(String scope) {
		return scopes != null && (scopes.contains(scope) || scopes.contains("*"));
	}
}
