package com.mugsun.boot.auth.spi;

/** 供长连接校验注册时的用户会话版本。 */
@FunctionalInterface
public interface SessionEpochPort {
	long currentEpoch(Long userId);
}
