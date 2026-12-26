package com.mugsun.boot.log.spi;

/**
 * 错误日志写入扩展点：单体版异步写本地库，微服务版异步投递到日志服务。
 */
@FunctionalInterface
public interface ErrorLogSink {

	void saveAsync(ErrorLogEntry entry);
}
