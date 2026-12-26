package com.mugsun.boot.log.spi;

/**
 * 数据变更审计写入扩展点：单体版写本地库，微服务版投递到日志服务统一落库。
 */
@FunctionalInterface
public interface DataAuditSink {

	void record(DataAuditEntry entry);
}
