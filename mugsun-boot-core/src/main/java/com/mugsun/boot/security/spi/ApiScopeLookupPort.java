package com.mugsun.boot.security.spi;

/**
 * 接口权限规则加载扩展点：单体版查本地库，微服务版经内部接口从 system 服务拉取快照。
 */
@FunctionalInterface
public interface ApiScopeLookupPort {

	/** 拉取当前全部启用中的接口权限规则及角色授权快照 */
	ApiScopeSnapshot loadSnapshot();
}
