package com.mugsun.boot.datasource.spi;

/**
 * 租户独立数据源配置快照（纯数据对象，零实体依赖）。
 */
public record TenantDatasourceConfig(
	String tenantCode,
	Integer isolationType,
	String dsUrl,
	String dsUsername,
	String dsPassword,
	String schemaName
) {
}
