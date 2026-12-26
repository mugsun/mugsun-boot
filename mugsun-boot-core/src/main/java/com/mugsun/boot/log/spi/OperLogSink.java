package com.mugsun.boot.log.spi;

/**
 * 操作日志写入扩展点：单体版绑定本地落库（含哈希链签名），微服务版异步投递到日志服务统一落库。
 */
@FunctionalInterface
public interface OperLogSink {

	void saveAsync(OperLogEntry entry);
}
