package com.mugsun.boot.auth;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Set;

/** 家族内的所有状态转换只使用同一 Redis 槽，用户索引和终端索引独立维护。 */
@Component
final class RefreshFamilyStore {
	private static final String FAMILY = "mugsun:auth:family:";
	private static final String REFRESH = "mugsun:auth:refresh:";
	private static final String ACCESS = "mugsun:auth:refresh:access:";
	private static final String RETIRED = "mugsun:auth:retired:";
	static final long EPOCH_CACHE_TTL_SECONDS = 30L;
	private static final String EPOCH = "mugsun:auth:epoch:";
	private static final String FAMILIES = "mugsun:auth:user_families:";
	private static final long TTL = AuthTokenSessionService.REFRESH_TTL_SECONDS;
	private static final String TTL_ARG = Long.toString(TTL);
	static final int FAMILY_LENGTH = 24;
	static final int REFRESH_LENGTH = FAMILY_LENGTH + 48;

	private static final DefaultRedisScript<Long> CREATE = new DefaultRedisScript<>("""
		if redis.call('EXISTS', KEYS[1]) == 1 then return 0 end
		redis.call('HSET', KEYS[1], 'uid', ARGV[1], 'tenant', ARGV[2], 'client', ARGV[3],
		    'timeout', ARGV[4], 'epoch', ARGV[5], 'refresh', ARGV[6], 'access', ARGV[7], 'generation', 1)
		redis.call('EXPIRE', KEYS[1], ARGV[8])
		return 1
		""", Long.class);

	// 不提前消费 refresh。短租约只用于释放中断的预留，提交还要核对所有者和版本。
	private static final DefaultRedisScript<List> RESERVE = new DefaultRedisScript<>("""
		local fields = redis.call('HMGET', KEYS[1], 'uid', 'tenant', 'client', 'timeout',
		    'epoch', 'generation', 'refresh', 'access')
		if not fields[7] then return {} end
		if fields[7] == ARGV[1] then
		    if not redis.call('SET', KEYS[2], ARGV[2], 'EX', 30, 'NX') then return {} end
		    fields[9] = 'reserved'
		elseif redis.call('GET', KEYS[3]) == fields[6] and redis.call('EXISTS', KEYS[4]) == 1 then
		    fields[9] = 'grace'
		elseif redis.call('EXISTS', KEYS[3]) == 1 then
		    fields[9] = 'stale'
		else
		    return {}
		end
		return fields
		""", List.class);

	private static final DefaultRedisScript<Long> COMMIT = new DefaultRedisScript<>("""
		if redis.call('GET', KEYS[2]) ~= ARGV[1]
		    or redis.call('HGET', KEYS[1], 'generation') ~= ARGV[2]
		    or redis.call('HGET', KEYS[1], 'refresh') ~= ARGV[3] then return 0 end
		local nextGen = redis.call('HINCRBY', KEYS[1], 'generation', 1)
		redis.call('HSET', KEYS[1], 'refresh', ARGV[4], 'access', ARGV[5])
		redis.call('EXPIRE', KEYS[1], ARGV[6])
		redis.call('SET', KEYS[3], nextGen, 'EX', ARGV[7])
		redis.call('SET', KEYS[4], '1', 'EX', ARGV[8])
		redis.call('DEL', KEYS[2])
		return 1
		""", Long.class);

	private static final DefaultRedisScript<Long> RELEASE = new DefaultRedisScript<>("""
		if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
		return 0
		""", Long.class);

	private static final DefaultRedisScript<List> REVOKE = new DefaultRedisScript<>("""
		local state = redis.call('HMGET', KEYS[1], 'uid', 'access', 'refresh', 'epoch')
		if not state[3] then return {} end
		if ARGV[4] ~= '' and state[2] ~= ARGV[4] then return {} end
		if ARGV[1] ~= '' and state[3] ~= ARGV[1] and redis.call('EXISTS', KEYS[3]) == 0 then return {} end
		if ARGV[2] ~= '' and (state[1] ~= ARGV[2] or tonumber(state[4]) >= tonumber(ARGV[3])) then return {} end
		redis.call('HINCRBY', KEYS[1], 'generation', 1)
		redis.call('HSET', KEYS[1], 'revoked', '1')
		redis.call('HDEL', KEYS[1], 'refresh', 'access')
		redis.call('DEL', KEYS[2])
		return {state[1], state[2]}
		""", List.class);

	// 滚动升级期间顺便缩短旧版写入的长 TTL，命中不能续期。
	private static final DefaultRedisScript<String> READ_EPOCH = new DefaultRedisScript<>("""
		local ttl = redis.call('TTL', KEYS[1])
		if ttl == -1 or ttl > tonumber(ARGV[1]) then redis.call('EXPIRE', KEYS[1], ARGV[1]) end
		return redis.call('GET', KEYS[1])
		""", String.class);

	// 乱序到达的提交回调不能覆盖更新的版本。
	private static final DefaultRedisScript<String> PUBLISH = new DefaultRedisScript<>("""
		local epoch = redis.call('GET', KEYS[1])
		if epoch and tonumber(epoch) >= tonumber(ARGV[1]) then return epoch end
		redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[2])
		return ARGV[1]
		""", String.class);

	private static final DefaultRedisScript<Long> INDEX = new DefaultRedisScript<>("""
		local now = tonumber(redis.call('TIME')[1])
		redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
		redis.call('ZADD', KEYS[1], now + tonumber(ARGV[2]), ARGV[1])
		return redis.call('EXPIRE', KEYS[1], ARGV[2])
		""", Long.class);

	private final StringRedisTemplate redis;

	RefreshFamilyStore(StringRedisTemplate redis) {
		this.redis = redis;
	}

	record State(Long userId, String tenant, String client, long timeout, long epoch, String generation,
				 String refresh, String access, String result) {
	}

	record Revoked(Long userId, String access) {
	}

	static List<String> keys(String id, String refresh) {
		String tag = "{" + id + "}";
		String prefix = REFRESH + tag + ":";
		return List.of(FAMILY + tag, prefix + "reservation", prefix + "used:" + refresh, prefix + "grace:" + refresh);
	}

	private static String userKey(String prefix, Long uid) {
		return prefix + "{" + uid + "}";
	}

	Long cachedEpoch(Long uid) {
		String epoch = redis.execute(READ_EPOCH, List.of(userKey(EPOCH, uid)), Long.toString(EPOCH_CACHE_TTL_SECONDS));
		return epoch == null ? null : Long.valueOf(epoch);
	}

	long publish(Long uid, long epoch) {
		return Long.parseLong(redis.execute(PUBLISH, List.of(userKey(EPOCH, uid)), Long.toString(epoch),
			Long.toString(EPOCH_CACHE_TTL_SECONDS)));
	}

	void index(Long uid, String id, String access) {
		redis.execute(INDEX, List.of(userKey(FAMILIES, uid)), id, Long.toString(TTL + 60));
		redis.opsForValue().set(ACCESS + access, id, Duration.ofSeconds(TTL + 60));
	}

	Set<String> families(Long uid) {
		Set<String> ids = redis.opsForZSet().range(userKey(FAMILIES, uid), 0, -1);
		return ids == null ? Set.of() : ids;
	}

	String lookup(String access) {
		return redis.opsForValue().get(ACCESS + access);
	}

	void markRetired(String access) {
		redis.opsForValue().set(RETIRED + access, "1", Duration.ofSeconds(AuthTokenSessionService.ACCESS_TIMEOUT_MAX));
	}

	boolean retired(String access) {
		return Boolean.TRUE.equals(redis.hasKey(RETIRED + access));
	}

	void forget(String access) {
		redis.delete(ACCESS + access);
	}

	boolean create(String id, Long uid, String tenant, String client, String access, long timeout, long epoch, String refresh) {
		return Long.valueOf(1).equals(redis.execute(CREATE, List.of(keys(id, refresh).getFirst()), uid.toString(),
			tenant, client == null ? "" : client, Long.toString(timeout), Long.toString(epoch), refresh, access, TTL_ARG));
	}

	State reserve(String id, String refresh, String owner) {
		List<?> row = redis.execute(RESERVE, keys(id, refresh), refresh, owner);
		if (row == null || row.size() != 9) {
			return null;
		}
		return new State(Long.valueOf((String) row.get(0)), (String) row.get(1), (String) row.get(2),
			Long.parseLong((String) row.get(3)), Long.parseLong((String) row.get(4)), (String) row.get(5),
			(String) row.get(6), (String) row.get(7), (String) row.get(8));
	}

	boolean commit(String id, State state, String owner, String refresh, String access) {
		return Long.valueOf(1).equals(redis.execute(COMMIT, keys(id, state.refresh()), owner, state.generation(),
			state.refresh(), refresh, access, TTL_ARG, Long.toString(AuthTokenSessionService.ROTATED_TOMBSTONE_SECONDS),
			Long.toString(AuthTokenSessionService.ROTATE_GRACE_SECONDS)));
	}

	boolean current(String id, String refresh) {
		return refresh.equals(redis.opsForHash().get(keys(id, refresh).getFirst(), "refresh"));
	}

	void release(String id, String owner) {
		redis.execute(RELEASE, List.of(keys(id, "").get(1)), owner);
	}

	Revoked revoke(String id, String refresh, Long uid, long before) {
		return revoke(id, refresh, uid, before, "");
	}

	Revoked revoke(String id, String refresh, Long uid, long before, String expectedAccess) {
		List<?> row = redis.execute(REVOKE, keys(id, refresh), refresh, uid == null ? "" : uid.toString(),
			Long.toString(before), expectedAccess);
		if (row == null || row.isEmpty()) {
			return null;
		}
		Long userId = Long.valueOf((String) row.getFirst());
		redis.opsForZSet().remove(userKey(FAMILIES, userId), id);
		return new Revoked(userId, (String) row.get(1));
	}
}
