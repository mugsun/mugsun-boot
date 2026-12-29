package com.mugsun.boot.datasource;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * RW-V3 写后即读主库粘滞窗口（{@link WriteStickyTracker} / {@link WriteStickyFilter}）TDD 单测。
 */
class WriteStickyTest {

	static class MutableClock extends Clock {
		private final AtomicLong epochMillis;

		MutableClock(long initialMillis) {
			this.epochMillis = new AtomicLong(initialMillis);
		}

		void advanceMillis(long delta) {
			epochMillis.addAndGet(delta);
		}

		@Override
		public ZoneId getZone() {
			return ZoneId.of("UTC");
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}

		@Override
		public Instant instant() {
			return Instant.ofEpochMilli(epochMillis.get());
		}
	}

	@AfterEach
	void cleanup() {
		assertThat(ReadOnlyContext.isPrimaryForced()).isFalse();
	}

	@Test
	@DisplayName("本地回退模式：markWrite 后在 write-sticky-ms 窗口内命中，过期后自动失效，不同租户/用户隔离")
	void localFallbackRespectsTtlAndTenantUserIsolation() {
		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setWriteStickyMs(2_000L);
		MutableClock clock = new MutableClock(1_000_000L);

		WriteStickyTracker tracker = new WriteStickyTracker(null, props, clock);
		assertThat(tracker.isSticky("000000", "u1")).isFalse();

		tracker.markWrite("000000", "u1");
		assertThat(tracker.isSticky("000000", "u1")).isTrue();
		assertThat(tracker.isSticky("000000", "u2")).isFalse();
		assertThat(tracker.isSticky("t2", "u1")).isFalse();

		clock.advanceMillis(1_999L);
		assertThat(tracker.isSticky("000000", "u1")).isTrue();

		clock.advanceMillis(2L);
		assertThat(tracker.isSticky("000000", "u1")).isFalse();
	}

	@Test
	@DisplayName("Redis 模式：写 Redis TTL 键并按 Redis hasKey 判定；Redis 异常时优雅降级本地窗口")
	@SuppressWarnings("unchecked")
	void redisModeWritesTtlKeyAndFallsBackOnRedisError() {
		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setWriteStickyMs(3_000L);
		MutableClock clock = new MutableClock(5_000_000L);

		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		ValueOperations<String, String> valueOps = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(valueOps);
		String expectedKey = WriteStickyTracker.KEY_PREFIX + "000000:1001";
		when(redis.hasKey(expectedKey)).thenReturn(Boolean.TRUE);

		WriteStickyTracker tracker = new WriteStickyTracker(redis, props, clock);
		tracker.markWrite("000000", "1001");
		verify(valueOps).set(eq(expectedKey), eq("1"), eq(Duration.ofMillis(3_000L)));
		assertThat(tracker.isSticky("000000", "1001")).isTrue();

		// Redis 故障时自动降级本地窗口不拖垮请求
		StringRedisTemplate brokenRedis = mock(StringRedisTemplate.class);
		when(brokenRedis.opsForValue()).thenThrow(new RuntimeException("redis down"));
		when(brokenRedis.hasKey(expectedKey)).thenThrow(new RuntimeException("redis down"));
		WriteStickyTracker fallbackTracker = new WriteStickyTracker(brokenRedis, props, clock);
		fallbackTracker.markWrite("000000", "1001");
		assertThat(fallbackTracker.isSticky("000000", "1001")).isTrue();
	}

	@Test
	@DisplayName("WriteStickyFilter：2xx 写请求写入粘滞窗口，紧随其后的 GET 读请求自动包裹 forcePrimary；非 2xx / 排除路径 / 开关关闭不生效")
	void filterMarks2xxWritesAndForcesPrimaryOnSubsequentGet() throws Exception {
		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setKeys(List.of("replica1"));
		props.setWriteStickyEnabled(true);
		props.setWriteStickyMs(2_000L);
		MutableClock clock = new MutableClock(2_000_000L);

		WriteStickyTracker tracker = new WriteStickyTracker(null, props, clock);
		WriteStickyFilter filter = new WriteStickyFilter(tracker, props,
			() -> new WriteStickyFilter.Actor("000000", "42"));

		// 1) POST 返回 400 -> 不写粘滞窗口
		MockHttpServletRequest badPost = new MockHttpServletRequest("POST", "/system/user/submit");
		MockHttpServletResponse badResp = new MockHttpServletResponse();
		filter.doFilter(badPost, badResp, (req, res) -> ((HttpServletResponse) res).setStatus(400));
		assertThat(tracker.isSticky("000000", "42")).isFalse();

		// 2) 排除路径（登录/日志上报）即使 200 也不写粘滞窗口
		MockHttpServletRequest loginPost = new MockHttpServletRequest("POST", "/auth/login");
		filter.doFilter(loginPost, new MockHttpServletResponse(), (req, res) -> ((HttpServletResponse) res).setStatus(200));
		assertThat(tracker.isSticky("000000", "42")).isFalse();

		// 3) 正常业务 POST 返回 200 -> 写入粘滞窗口
		MockHttpServletRequest okPost = new MockHttpServletRequest("POST", "/system/user/submit");
		filter.doFilter(okPost, new MockHttpServletResponse(), (req, res) -> ((HttpServletResponse) res).setStatus(200));
		assertThat(tracker.isSticky("000000", "42")).isTrue();

		// 4) 紧随其后的 GET 读请求 -> 在 FilterChain 内强制走主库，退出后精确恢复
		AtomicBoolean forcedDuringGet = new AtomicBoolean(false);
		MockHttpServletRequest getReq = new MockHttpServletRequest("GET", "/system/user/page");
		filter.doFilter(getReq, new MockHttpServletResponse(), (req, res) -> forcedDuringGet.set(ReadOnlyContext.isPrimaryForced()));
		assertThat(forcedDuringGet.get()).isTrue();
		assertThat(ReadOnlyContext.isPrimaryForced()).isFalse();

		// 5) 窗口过期后 GET 不再强制走主库
		clock.advanceMillis(2_500L);
		AtomicBoolean forcedAfterExpire = new AtomicBoolean(true);
		filter.doFilter(new MockHttpServletRequest("GET", "/system/user/page"), new MockHttpServletResponse(),
			(req, res) -> forcedAfterExpire.set(ReadOnlyContext.isPrimaryForced()));
		assertThat(forcedAfterExpire.get()).isFalse();

		// 6) 关闭 write-sticky 或 write-sticky-ms=0 时零开销直通
		props.setWriteStickyMs(0);
		WriteStickyTracker mockTracker = mock(WriteStickyTracker.class);
		WriteStickyFilter disabledFilter = new WriteStickyFilter(mockTracker, props,
			() -> new WriteStickyFilter.Actor("000000", "42"));
		FilterChain passThrough = (req, res) -> ((HttpServletResponse) res).setStatus(200);
		disabledFilter.doFilter(new MockHttpServletRequest("POST", "/system/user/submit"), new MockHttpServletResponse(), passThrough);
		verifyNoInteractions(mockTracker);
	}
}
