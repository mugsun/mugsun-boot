package com.mugsun.boot.ratelimit;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/** 每分钟固定窗口。Redis 服务器决定分钟边界，脚本只访问一个键。 */
@Component
public class RedisRateLimiter {
	private static final String PREFIX = "mugsun:rl:minute:";
	private static final DefaultRedisScript<Long> TAKE = new DefaultRedisScript<>("""
		local now = redis.call('TIME')
		local ttl = (60 - tonumber(now[1]) % 60) * 1000 - math.floor(tonumber(now[2]) / 1000)
		local n = redis.call('INCR', KEYS[1])
		if n == 1 or redis.call('PTTL', KEYS[1]) < 0 then
		  redis.call('PEXPIRE', KEYS[1], ttl)
		end
		return n
		""", Long.class);

	private final StringRedisTemplate redis;
	private final Cache<String, Window> fallback = Caffeine.newBuilder()
		.maximumSize(10000).expireAfterWrite(Duration.ofMinutes(1)).build();

	public RedisRateLimiter(Optional<StringRedisTemplate> redis,
			@Value("${mugsun.redis.dev-fallback-applied:false}") boolean localOnly) {
		this.redis = localOnly ? null : redis.orElse(null);
	}

	/** 调用方传入业务名前缀和稳定标识，例如 openapi:1。 */
	public boolean tryAcquire(String id, int perMinute) {
		if (perMinute <= 0) {
			return true;
		}
		if (redis != null) {
			try {
				Long count = redis.execute(TAKE, List.of(PREFIX + id));
				if (count != null) {
					return count <= perMinute;
				}
			} catch (org.springframework.dao.DataAccessException ex) {
				// 连接不可用时由本机的有界窗口维持服务。
			}
		}
		Window window = fallback.asMap().compute(id, (key, previous) -> {
			long minute = System.currentTimeMillis() / 60000L;
			return previous == null || previous.minute() != minute
				? new Window(minute, 1) : new Window(minute, previous.count() + 1);
		});
		return window.count() <= perMinute;
	}

	private record Window(long minute, long count) {
	}
}
