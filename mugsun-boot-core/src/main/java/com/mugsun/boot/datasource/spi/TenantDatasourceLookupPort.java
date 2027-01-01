package com.mugsun.boot.datasource.spi;

import com.mugsun.boot.datasource.spi.TenantDatasourceConfig.Revision;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 租户独立数据源配置查询扩展点：单体版直连本地表并做存量明文密码回填，微服务版经内部接口从 system 服务拉取。
 */
public interface TenantDatasourceLookupPort {

	/** 拉取全部启用中的租户独立数据源配置（含已解密的数据库连接密码） */
	List<TenantDatasourceConfig> listEnabled();

	default Map<String, Revision> enabledVersions() {
		return listEnabled().stream().collect(Collectors.toMap(
			TenantDatasourceConfig::tenantCode, TenantDatasourceConfig::revision));
	}

	default Revision enabledVersion(String code) {
		return enabledVersions().get(code);
	}

	default TenantDatasourceConfig findEnabled(String code) {
		return listEnabled().stream().filter(c -> code.equals(c.tenantCode())).findFirst().orElse(null);
	}

	/** 启动期存量明文密码一次性 SM4 加密回填（远程实现为空操作，由 system 服务本地完成） */
	default void encryptLegacyPasswords() {
	}
}
