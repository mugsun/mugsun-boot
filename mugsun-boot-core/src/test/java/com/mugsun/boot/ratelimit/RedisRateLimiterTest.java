package com.mugsun.boot.ratelimit;

import com.mugsun.boot.support.RedisFixture;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class RedisRateLimiterTest {
	@Test
	void concurrentReplicasShareOneWindowWithExpiry() throws Exception {
		try (var fixture = new RedisFixture()) {
			var a = new RedisRateLimiter(Optional.of(fixture.redis), false);
			var b = new RedisRateLimiter(Optional.of(fixture.redis), false);
			// 预置本窗口，避免测试恰好跨过分钟边界。
			fixture.redis.opsForValue().set("mugsun:rl:minute:s1", "1", 60, TimeUnit.SECONDS);
			long accepted = IntStream.range(0, 120).parallel()
				.filter(i -> (i % 2 == 0 ? a : b).tryAcquire("s1", 31)).count();
			assertThat(accepted).isEqualTo(30);
			assertThat(fixture.redis.opsForValue().get("mugsun:rl:minute:s1")).isEqualTo("121");
			assertThat(a.tryAcquire("v1", 1)).isTrue();
			assertThat(fixture.redis.getExpire("mugsun:rl:minute:v1", TimeUnit.MILLISECONDS))
				.isBetween(-2L, 60000L).isNotEqualTo(-1L);
		}
	}

	@Test
	void boundedLocalFallbackWhenAbsentOrDisconnected() {
		var redis = mock(StringRedisTemplate.class);
		when(redis.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(), anyList()))
			.thenThrow(new RedisConnectionFailureException("v1"));
		for (var local : List.of(new RedisRateLimiter(Optional.empty(), false),
				new RedisRateLimiter(Optional.of(redis), false))) {
			assertThat(local.tryAcquire("s1", 0)).isTrue();
			assertThat(local.tryAcquire("s1", 1)).isTrue();
			assertThat(local.tryAcquire("s1", 1)).isFalse();
			assertThat(local.tryAcquire("v1", 1)).isTrue();
		}
	}

	@Test
	void scriptUsesOnlyOneClusterKeyAndRepairsMissingExpiry() throws Exception {
		var redis = mock(StringRedisTemplate.class);
		when(redis.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(), anyList())).thenAnswer(call -> {
			List<String> keys = call.getArgument(1);
			RedisScript<Long> script = call.getArgument(0);
			assertThat(keys).containsExactly("mugsun:rl:minute:s1");
			assertThat(script.getScriptAsString()).contains("INCR", "PEXPIRE", "KEYS[1]").doesNotContain("KEYS[2]");
			return 2L;
		});
		assertThat(new RedisRateLimiter(Optional.of(redis), false).tryAcquire("s1", 1)).isFalse();
		try (var fixture = new RedisFixture()) {
			String key = "mugsun:rl:minute:s1";
			fixture.redis.opsForValue().set(key, "1");
			assertThat(new RedisRateLimiter(Optional.of(fixture.redis), false).tryAcquire("s1", 1)).isFalse();
			long ttl = fixture.redis.getExpire(key, TimeUnit.MILLISECONDS);
			// 正好跨过分钟边界时键可能已经到期。
			assertThat(ttl).isBetween(-2L, 60000L).isNotEqualTo(-1L);
		}
	}
}
