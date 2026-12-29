package com.mugsun.boot.datasource;

import com.mugsun.boot.common.constant.TenantConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;

/**
 * RW-V3 跨请求写后即读（Read-Your-Own-Writes）主库粘滞窗口追踪器：
 * <p>同一租户下同一用户成功完成非幂等写请求后，记录 TTL（默认 2s，可配
 * {@code mugsun.datasource.read-replica.write-sticky-ms}）粘滞标记；窗口内的后续只读请求自动走主库。
 * 优先使用 Redis 跨多副本共享，未配置 Redis 或 Redis 异常时无感降级到本地有界 TTL 缓存。
 */
@Component
public class WriteStickyTracker {

	private static final Logger log = LoggerFactory.getLogger(WriteStickyTracker.class);

	public static final String KEY_PREFIX = "mugsun:rw:sticky:";
	private static final int MAX_LOCAL_ENTRIES = 10_000;

	private final StringRedisTemplate redisTemplate;
	private final ReadReplicaProperties properties;
	private final Clock clock;
	private final ConcurrentHashMap<String, Long> localExpiry = new ConcurrentHashMap<>();

	@Autowired
	public WriteStickyTracker(ObjectProvider<StringRedisTemplate> redisProvider, ReadReplicaProperties properties) {
		this(redisProvider == null ? null : redisProvider.getIfAvailable(), properties, Clock.systemUTC());
	}

	WriteStickyTracker(StringRedisTemplate redisTemplate, ReadReplicaProperties properties, Clock clock) {
		this.redisTemplate = redisTemplate;
		this.properties = properties == null ? new ReadReplicaProperties() : properties;
		this.clock = clock == null ? Clock.systemUTC() : clock;
	}

	/** 标记指定租户+操作人刚完成一次成功写操作，开启写后即读主库粘滞窗口。 */
	public void markWrite(String tenantId, String actorId) {
		long ttlMs = properties.getWriteStickyMs();
		if (ttlMs <= 0 || actorId == null || actorId.isBlank()) {
			return;
		}
		String key = buildKey(tenantId, actorId);
		if (redisTemplate != null) {
			try {
				redisTemplate.opsForValue().set(key, "1", Duration.ofMillis(ttlMs));
				return;
			} catch (RuntimeException ex) {
				log.debug("WriteSticky Redis 写入失败，降级本地粘滞窗口：{}", ex.getClass().getSimpleName());
			}
		}
		putLocal(key, ttlMs);
	}

	/** 判断指定租户+操作人是否处于写后即读主库粘滞窗口内。 */
	public boolean isSticky(String tenantId, String actorId) {
		if (properties.getWriteStickyMs() <= 0 || actorId == null || actorId.isBlank()) {
			return false;
		}
		String key = buildKey(tenantId, actorId);
		if (checkLocal(key)) {
			return true;
		}
		if (redisTemplate != null) {
			try {
				return Boolean.TRUE.equals(redisTemplate.hasKey(key));
			} catch (RuntimeException ex) {
				log.debug("WriteSticky Redis 读取失败，回退本地粘滞窗口：{}", ex.getClass().getSimpleName());
			}
		}
		return false;
	}

	/** 清空本地回退缓存（供测试隔离使用）。 */
	public void clearLocal() {
		localExpiry.clear();
	}

	private void putLocal(String key, long ttlMs) {
		long now = clock.millis();
		if (localExpiry.size() >= MAX_LOCAL_ENTRIES) {
			localExpiry.entrySet().removeIf(e -> e.getValue() <= now);
			if (localExpiry.size() >= MAX_LOCAL_ENTRIES) {
				localExpiry.clear();
			}
		}
		localExpiry.put(key, now + ttlMs);
	}

	private boolean checkLocal(String key) {
		Long expiresAt = localExpiry.get(key);
		if (expiresAt == null) {
			return false;
		}
		if (expiresAt > clock.millis()) {
			return true;
		}
		localExpiry.remove(key, expiresAt);
		return false;
	}

	static String buildKey(String tenantId, String actorId) {
		String tenant = (tenantId == null || tenantId.isBlank()) ? TenantConstants.DEFAULT_TENANT_ID : tenantId.trim();
		return KEY_PREFIX + tenant + ":" + actorId.trim();
	}
}
