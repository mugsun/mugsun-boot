package com.mugsun.boot.security.spi;

/**
 * 等保合规自检 TOTP 探针（SPI）：解耦安全合规报告与认证模块，拆分微服务时允许跨服务或按模块装配探测。
 */
public interface ComplianceTotpProbe {

	/** TOTP 双因子认证服务是否处于激活状态 */
	boolean isTotpActive();
}
