package com.mugsun.boot.client.spi;

/**
 * 登录客户端策略查询扩展点：单体版直连 sys_client，微服务版经内部接口向 system 服务查询。
 */
@FunctionalInterface
public interface ClientLookupPort {

	/** 按客户端标识查询策略；未配置返回 {@code null} */
	ClientPolicy findByClientId(String clientId);
}
