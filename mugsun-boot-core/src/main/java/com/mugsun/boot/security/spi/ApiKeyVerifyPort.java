package com.mugsun.boot.security.spi;

import java.util.Set;

/**
 * API 密钥验签端口（SPI）：供 {@code mugsun-boot-ai} 的 MCP Server 等模块校验 {@code SysApiKey}，
 * 无需直连 {@code system} 域 Mapper。
 */
public interface ApiKeyVerifyPort {

	/**
	 * 校验 AK/SK 是否有效、启用、未过期、租户可用且允许访问指定路径。
	 *
	 * @param accessKey   访问标识（AK）
	 * @param secretKey   密钥（SK）
	 * @param requestPath 请求路径（如 {@code /api/mcp}）
	 * @return 校验结果（区分 401 认证失败与 403 越权/租户停用）
	 */
	VerifyOutcome verify(String accessKey, String secretKey, String requestPath);

	/** 已通过认证的 API 密钥主体信息 */
	record VerifiedApiKey(String accessKey, String tenantId, Set<String> scopes, String apiPath) {
	}

	/** 校验结果：valid=true 时 key 非空；valid=false 时 forbidden=true 表示 403，否则 401 */
	record VerifyOutcome(boolean valid, boolean forbidden, String reason, VerifiedApiKey key) {
		public static VerifyOutcome ok(VerifiedApiKey key) {
			return new VerifyOutcome(true, false, null, key);
		}

		public static VerifyOutcome unauthorized(String reason) {
			return new VerifyOutcome(false, false, reason, null);
		}

		public static VerifyOutcome forbidden(String reason) {
			return new VerifyOutcome(false, true, reason, null);
		}
	}
}
