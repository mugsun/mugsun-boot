package com.mugsun.boot.system.spi;

/**
 * 附件登记摘要（纯数据对象，零实体依赖）。
 */
public record AttachSummary(
	Long id,
	String name,
	String url,
	String accessLevel,
	String path,
	Long createUser,
	String tenantId
) {
}
