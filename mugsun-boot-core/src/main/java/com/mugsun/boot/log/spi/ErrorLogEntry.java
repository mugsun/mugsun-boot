package com.mugsun.boot.log.spi;

/**
 * 错误异常日志记录负载（纯数据对象，零实体依赖）。
 */
public record ErrorLogEntry(
	String traceId,
	String requestUri,
	String requestMethod,
	String exceptionClass,
	String message,
	String locationClass,
	String locationFile,
	String locationMethod,
	Integer locationLine,
	String stacktrace,
	Integer status,
	String operator
) {
}
