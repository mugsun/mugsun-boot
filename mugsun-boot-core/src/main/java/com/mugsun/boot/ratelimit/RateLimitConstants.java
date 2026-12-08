package com.mugsun.boot.ratelimit;

import java.util.Set;

/**
 * 动态限流常量：维度、请求方法、状态、Redis 频道与桶键前缀。
 */
public interface RateLimitConstants {

	/** 限流维度：全局共享配额 */
	String TYPE_GLOBAL = "GLOBAL";
	/** 限流维度：按客户端 IP */
	String TYPE_IP = "IP";
	/** 限流维度：按当前登录用户（未登录自动回退客户端 IP） */
	String TYPE_USER = "USER";
	/** 限流维度：按当前租户（未登录自动回退客户端 IP） */
	String TYPE_TENANT = "TENANT";

	Set<String> VALID_TYPES = Set.of(TYPE_GLOBAL, TYPE_IP, TYPE_USER, TYPE_TENANT);

	/** HTTP 方法：全部方法 */
	String METHOD_ALL = "ALL";
	Set<String> VALID_METHODS = Set.of(METHOD_ALL, "GET", "POST", "PUT", "DELETE", "PATCH");

	/** 规则状态：启用 / 禁用 */
	int STATUS_ENABLE = 1;
	int STATUS_DISABLE = 0;

	/** Redis Pub/Sub 规则重载广播频道 */
	String REDIS_RELOAD_CHANNEL = "mugsun:ratelimit:reload";

	/** Bucket4j 分布式令牌桶键前缀 */
	String BUCKET_KEY_PREFIX = "mugsun:rl:dyn:";
}
