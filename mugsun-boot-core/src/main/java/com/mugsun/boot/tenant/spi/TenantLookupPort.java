package com.mugsun.boot.tenant.spi;

import java.util.Map;
import java.util.Set;

/**
 * 租户与套餐元数据查询扩展点：单体版直连本地租户表，微服务版经内部接口向 system 服务查询。
 */
public interface TenantLookupPort {

	/** 按租户编号查询租户核心快照；不存在返回 {@code null} */
	TenantSnapshot findByCode(String tenantCode);

	/** 是否存在未删除的该编号租户（不走缓存，供写入前校验） */
	boolean activeTenantExists(String tenantCode);

	/** 加载套餐允许的前端路由 name 集合 */
	Set<String> findPackageMenuKeys(Long packageId);

	/** 统计指定租户下的活跃用户数（供账号配额校验） */
	long countUsers(String tenantCode);

	/** 拉取全平台未删除租户的「编号 → 名称」映射（供图表标签展示） */
	Map<String, String> listTenantNames();
}
