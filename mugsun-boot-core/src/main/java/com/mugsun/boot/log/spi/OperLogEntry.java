package com.mugsun.boot.log.spi;

/**
 * 操作审计日志记录负载（纯数据对象，零持久化与实体依赖）。
 */
public record OperLogEntry(
	String title,
	String method,
	String requestMethod,
	String requestUri,
	String params,
	String operator,
	String ip,
	Integer status,
	String errorMsg,
	Long duration
) {
}
