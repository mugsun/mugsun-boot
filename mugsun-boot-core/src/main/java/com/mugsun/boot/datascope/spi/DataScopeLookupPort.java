package com.mugsun.boot.datascope.spi;

import java.util.List;

/**
 * 数据权限查询扩展点：单体版查本地用户/角色/部门/规则表，微服务版经内部接口向 system 服务查询。
 */
public interface DataScopeLookupPort {

	/** 预解析指定用户的全部角色数据权限范围与关联部门/子树/自定义 SQL */
	UserDataScope resolveUserScope(Long userId);

	/** 拉取全部启用中的受控表数据权限规则 */
	List<DataScopeRule> listEnabledRules();
}
