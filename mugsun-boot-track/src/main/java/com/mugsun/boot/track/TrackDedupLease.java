package com.mugsun.boot.track;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/** 一次接收仅持有短租约。过期后重新认领的事件有独立所有者，旧批次无权改变它。 */
final class TrackDedupLease {
	private static final Logger log = LoggerFactory.getLogger(TrackDedupLease.class);
	static final Duration DEFAULT_TTL = Duration.ofSeconds(90);
	static final TrackDedupLease NONE = new TrackDedupLease(null, null, null);
	static final DefaultRedisScript<Long> FINISH = new DefaultRedisScript<>("""
		local current = redis.call('GET', KEYS[1])
		if current and current ~= ARGV[1] then return 0 end
		if ARGV[2] == '0' then return redis.call('DEL', KEYS[1]) end
		redis.call('SET', KEYS[1], '1', 'EX', ARGV[2])
		return 1
		""", Long.class);

	private final StringRedisTemplate redis;
	private final String key;
	private final String owner;

	private TrackDedupLease(StringRedisTemplate redis, String key, String owner) {
		this.redis = redis;
		this.key = key;
		this.owner = owner;
	}

	/** 返回 null 表示已有租约或已提交。Redis 不可用时仍由数据库唯一键判重。 */
	static TrackDedupLease acquire(StringRedisTemplate redis, String key, Duration ttl) {
		String owner = UUID.randomUUID().toString();
		try {
			Boolean first = redis.opsForValue().setIfAbsent(key, owner, ttl);
			if (Boolean.FALSE.equals(first)) {
				return null;
			}
			return new TrackDedupLease(redis, key, owner);
		} catch (RuntimeException ex) {
			log.warn("埋点短租约不可用，由数据库去重");
			return NONE;
		}
	}

	void release() {
		finish(0);
	}

	void finish(long committedSeconds) {
		if (redis == null) {
			return;
		}
		// 停机中断会使 Redis 客户端立即取消命令，收尾结束后恢复中断状态。
		boolean interrupted = Thread.interrupted();
		try {
			redis.execute(FINISH, List.of(key), owner, Long.toString(committedSeconds));
		} catch (RuntimeException ex) {
			log.warn("埋点租约更新失败，等待短租约过期");
		} finally {
			if (interrupted) {
				Thread.currentThread().interrupt();
			}
		}
	}
}
