package com.mugsun.boot.security.spi;

import java.util.Map;

/**
 * 等保合规自检审计链验签端口（SPI）：解耦安全合规报告与操作日志服务。
 */
public interface OperLogChainVerifyPort {

	/**
	 * 校验最近 {@code limit} 条操作日志的 SM3 哈希链与 SM2 签名完整性。
	 *
	 * @param limit 校验窗口条数上限
	 * @return 含 {@code valid} / {@code verified} / {@code reason} 字段的验签结果
	 */
	Map<String, Object> verifyChain(int limit);
}
