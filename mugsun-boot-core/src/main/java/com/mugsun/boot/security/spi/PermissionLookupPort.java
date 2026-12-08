package com.mugsun.boot.security.spi;

import java.util.List;

/**
 * RBAC 权限与角色查询扩展点：单体版直连本地库，微服务版由 system 服务提供（带 L1 缓存与失效同步）。
 */
public interface PermissionLookupPort {

	/** 按全局用户编号查询菜单权限码列表（超管返回 {@code ["*"]}） */
	List<String> findPermissions(Long userId);

	/** 按全局用户编号查询角色编码列表 */
	List<String> findRoles(Long userId);
}
