package com.mugsun.boot.log.spi;

/**
 * 通用业务日志记录负载（纯数据对象，零实体依赖）。
 */
public record UsualLogEntry(
	String tenantId,
	String logLevel,
	String logId,
	String logData,
	String requestUri,
	String method,
	String remoteIp,
	String userAgent
) {
}
