package com.mugsun.boot.auth.lock;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 验证 RedisLoginLockStore.findLockedKeys 走单次 MGET 且自动去重、过滤空值（消除登录日志分页 2N Redis 往返）。
 */
class RedisLoginLockStoreTest {

	@Test
	@SuppressWarnings("unchecked")
	void findLockedKeysUsesSingleDeduplicatedMultiGet() {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		ValueOperations<String, String> ops = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(ops);
		when(ops.multiGet(List.of("mugsun:login:lock:000000:alice", "mugsun:login:lock:000000:bob")))
			.thenReturn(Arrays.asList("manual", null));

		RedisLoginLockStore store = new RedisLoginLockStore(redis);
		Set<String> locked = store.findLockedKeys(Arrays.asList("000000:alice", null, "000000:bob", "000000:alice"));

		assertThat(locked).containsExactly("000000:alice");
		verify(ops, times(1)).multiGet(List.of("mugsun:login:lock:000000:alice", "mugsun:login:lock:000000:bob"));
	}

	@Test
	void findLockedKeysSkipsRedisWhenEmptyOrAllNull() {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		RedisLoginLockStore store = new RedisLoginLockStore(redis);

		assertThat(store.findLockedKeys(null)).isEmpty();
		assertThat(store.findLockedKeys(List.of())).isEmpty();
		assertThat(store.findLockedKeys(Arrays.asList(null, null))).isEmpty();
		verifyNoInteractions(redis);
	}
}
