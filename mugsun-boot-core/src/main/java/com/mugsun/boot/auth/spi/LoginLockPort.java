package com.mugsun.boot.auth.spi;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 登录锁定查询与管理端口（SPI）：解耦日志域（登录日志解锁）和系统域（用户锁定列表/人工锁定）
 * 对 {@code auth.LoginLockService} 具体实现的循环依赖。
 */
public interface LoginLockPort {

	String keyOf(String tenantId, String username);

	String usernameOf(String lockKey);

	boolean isLocked(String lockKey);

	Set<String> findLockedKeys(Collection<String> lockKeys);

	List<Map<String, Object>> list(String tenantId);

	void manualLock(String lockKey, String reason, Integer minutes, String operator);

	void clear(String lockKey);
}
