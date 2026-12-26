package com.mugsun.boot.tenant.spi;

import java.time.LocalDateTime;

/**
 * 租户核心元数据快照（纯数据对象，零实体依赖）。
 */
public record TenantSnapshot(
	String tenantCode,
	String tenantName,
	Integer status,
	LocalDateTime expireTime,
	Long packageId,
	Integer accountCount,
	Integer captchaEnabled,
	String captchaTypes
) {
}
