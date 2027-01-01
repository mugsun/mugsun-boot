package com.mugsun.boot.log.spi;

import java.time.LocalDateTime;

/**
 * 登录日志记录负载（纯数据对象，零实体依赖）。
 */
public record LoginLogEntry(
	String username,
	String ip,
	String userAgent,
	String browser,
	String os,
	String loginLocation,
	String device,
	String tenantId,
	Integer status,
	String msg,
	String grantType,
	LocalDateTime loginTime,
	String lockKeyHash
) {
}
