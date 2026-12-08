package com.mugsun.boot.oauth.spi;

/**
 * 租户删除时的 OAuth 客户端与令牌清理扩展点：单体版直连本地 OAuthService，微服务版委托 auth 服务清理。
 */
public interface OAuthTenantPurgePort {

	/** 删除指定租户的全部 OAuth 客户端记录 */
	void removeByTenantCode(String tenantCode);

	/** 撤销指定租户的全部 OAuth 访问与刷新令牌 */
	void revokeTokensByTenantCode(String tenantCode);
}
