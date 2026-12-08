package com.mugsun.boot.log.spi;

/**
 * 数据变更审计记录负载（纯数据对象，零实体依赖）。
 */
public record DataAuditEntry(
	String bizTable,
	String bizId,
	String beforeData,
	String afterData,
	String changeContent,
	String operator,
	String action,
	String httpMethod,
	String requestPath,
	String clientIp
) {
}
