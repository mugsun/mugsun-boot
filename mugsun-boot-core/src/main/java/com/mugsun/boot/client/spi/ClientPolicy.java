package com.mugsun.boot.client.spi;

/**
 * 登录客户端策略快照（纯数据对象，零实体依赖）。
 */
public record ClientPolicy(
	String clientId,
	Integer captchaEnabled,
	Integer maxOnline,
	Integer tokenTimeout,
	Integer status
) {
}
