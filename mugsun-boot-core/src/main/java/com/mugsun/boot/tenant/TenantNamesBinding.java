package com.mugsun.boot.tenant;

import com.mugsun.boot.tenant.spi.TenantLookupPort;
import org.springframework.stereotype.Component;

/**
 * 将容器中的 {@link TenantLookupPort} 绑定到 {@link TenantNames}，避免静态工具类直连租户表。
 */
@Component
public class TenantNamesBinding {

	public TenantNamesBinding(TenantLookupPort tenantLookup) {
		TenantNames.setNameSupplier(tenantLookup::listTenantNames);
	}
}
