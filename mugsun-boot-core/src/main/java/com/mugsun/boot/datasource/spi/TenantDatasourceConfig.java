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
	String schemaName,
	Revision revision
) {
	/** 配置删除后重新建立时，即使版本同为 1 也能识别新记录。 */
	public record Revision(Long id, Long version) {
	}

	public TenantDatasourceConfig(String tenantCode, Integer isolationType, String dsUrl,
			String dsUsername, String dsPassword, String schemaName) {
		this(tenantCode, isolationType, dsUrl, dsUsername, dsPassword, schemaName, new Revision(null, 1L));
	}
}
