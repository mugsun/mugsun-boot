package com.mugsun.boot.log.spi;

/**
 * 访问日志写入扩展点：单体版异步写本地库，微服务版异步投递到日志服务。
 */
@FunctionalInterface
public interface ApiLogSink {

	void saveAsync(ApiLogEntry entry);
}
