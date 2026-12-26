package com.mugsun.boot.cache;

import java.util.List;

/**
 * 业务缓存键白名单：供缓存管理接口（{@link CacheController}）与定时缓存清理任务
 * （{@link com.mugsun.boot.job.CacheEvictProcessor}）共用，避免任务层反向依赖控制器。
 * <p>安全边界采用显式白名单（{@link #ALLOWED_GROUPS}），而非黑名单：凡认证/刷新令牌
 * （{@code Authorization:*}、{@code mugsun:auth:*}、{@code mugsun:oauth:*}）、二次验证/找回密码/短信验证码、
 * WebSocket 票据、预签名凭证、滑块验证码、社交登录态、登录锁定、防重提交与限流计数键一律默认拒绝，
 * 防止未来新增敏感键因漏配黑名单而暴露。
 */
public final class CacheKeyWhitelist {

	/** 允许管理的业务缓存分组白名单（显式枚举，默认拒绝一切未登记前缀；严禁放行 mugsun:track 等含令牌/限流/流队列的前缀） */
	public static final List<String> ALLOWED_GROUPS = List.of(
		"mugsun:serial",
		"mugsun:dict",
		"mugsun:config",
		"mugsun:param",
		"mugsun:region"
	);

	private CacheKeyWhitelist() {
	}

	/** 判断单个键是否在白名单允许范围内；分组、列键、看值、删除与定时清理共用这一条 */
	public static boolean allowedKey(String key) {
		if (key == null || key.isBlank()) {
			return false;
		}
		for (String group : ALLOWED_GROUPS) {
			if (key.equals(group) || key.startsWith(group + ":")) {
				return true;
			}
		}
		return false;
	}

	/** 判断分组前缀是否合法且落在白名单允许范围内（拒绝通配符与非白名单前缀） */
	public static boolean allowedGroup(String group) {
		if (group == null || group.isBlank() || group.contains("*") || group.contains("?")
			|| group.contains("[") || group.contains("]") || group.contains("{") || group.contains("}")) {
			return false;
		}
		return allowedKey(group);
	}
}
