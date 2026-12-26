package com.mugsun.boot.log.spi;

/**
 * 通用日志写入扩展点：单体版写本地库，微服务版投递到日志服务统一落库。
 */
@FunctionalInterface
public interface UsualLogSink {

	void record(UsualLogEntry entry);
}
