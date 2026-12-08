package com.mugsun.boot.log.spi;

/**
 * 接口访问日志记录负载（纯数据对象，零实体依赖）。
 */
public record ApiLogEntry(
	String traceId,
	String title,
	String method,
	String requestMethod,
	String requestUri,
	String params,
	String operator,
	String ip,
	String userAgent,
	Integer status,
	Long duration,
	Integer slow,
	String errorMsg
) {
}
