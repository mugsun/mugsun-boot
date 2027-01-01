package com.mugsun.boot.datasource.mapper;

import com.mugsun.boot.datasource.entity.SysTenantDatasource;
import com.mybatisflex.core.BaseMapper;
import com.mybatisflex.core.query.QueryWrapper;

public interface SysTenantDatasourceMapper extends BaseMapper<SysTenantDatasource> {

	default int updateVersioned(SysTenantDatasource patch, long previous) {
		patch.setConfigVersion(Math.incrementExact(previous));
		return updateByQuery(patch, QueryWrapper.create().eq("id", patch.getId()).eq("config_version", previous));
	}

	default QueryWrapper enabledVersions() {
		return QueryWrapper.create().select("id", "tenant_code", "config_version").eq("status", 1);
	}

}
