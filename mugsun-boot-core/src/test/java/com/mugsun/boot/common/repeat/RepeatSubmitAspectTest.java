package com.mugsun.boot.common.repeat;

import com.mugsun.boot.tenant.TenantContext;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.Signature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 防重复提交切面核心纪律测试：
 * 1. 无自定义 toString() 的不同 DTO 实例（字段值相同）必须算出同一锁键；
 * 2. 不同租户调用同一接口必须生成隔离锁键；
 * 3. interval=0 释放锁必须走 Lua CAS 校验 owner token，禁止直接 delete(key) 误删他人锁。
 */
class RepeatSubmitAspectTest {

	static class PlainPayload {
		public final String username;
		public final int age;

		PlainPayload(String username, int age) {
			this.username = username;
			this.age = age;
		}
	}

	@AfterEach
	void clearTenant() {
		TenantContext.clear();
	}

	private ProceedingJoinPoint mockJoinPoint(Object... args) throws Throwable {
		ProceedingJoinPoint pjp = mock(ProceedingJoinPoint.class);
		Signature sig = mock(Signature.class);
		when(sig.getDeclaringTypeName()).thenReturn("com.mugsun.boot.DemoController");
		when(sig.getName()).thenReturn("submit");
		when(pjp.getSignature()).thenReturn(sig);
		when(pjp.getArgs()).thenReturn(args);
		when(pjp.proceed()).thenReturn("ok");
		return pjp;
	}

	private RepeatSubmit mockAnnotation(long interval) {
		RepeatSubmit ann = mock(RepeatSubmit.class);
		when(ann.interval()).thenReturn(interval);
		when(ann.message()).thenReturn("请勿重复提交");
		return ann;
	}

	@Test
	void identicalPlainDtosWithoutToStringProduceSameLockKey() throws Throwable {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked")
		ValueOperations<String, String> ops = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(ops);
		when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);

		RepeatSubmitAspect aspect = new RepeatSubmitAspect(redis);
		RepeatSubmit ann = mockAnnotation(3000L);

		TenantContext.set("000000");
		aspect.around(mockJoinPoint(new PlainPayload("alice", 20)), ann);
		aspect.around(mockJoinPoint(new PlainPayload("alice", 20)), ann);

		ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
		verify(ops, org.mockito.Mockito.times(2)).setIfAbsent(keyCaptor.capture(), anyString(), any(Duration.class));
		List<String> keys = keyCaptor.getAllValues();
		assertThat(keys.get(0)).isEqualTo(keys.get(1));
	}

	@Test
	void differentTenantsProduceIsolatedLockKeys() throws Throwable {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked")
		ValueOperations<String, String> ops = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(ops);
		when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);

		RepeatSubmitAspect aspect = new RepeatSubmitAspect(redis);
		RepeatSubmit ann = mockAnnotation(3000L);

		TenantContext.set("tenant-a");
		aspect.around(mockJoinPoint(new PlainPayload("alice", 20)), ann);
		TenantContext.set("tenant-b");
		aspect.around(mockJoinPoint(new PlainPayload("alice", 20)), ann);

		ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
		verify(ops, org.mockito.Mockito.times(2)).setIfAbsent(keyCaptor.capture(), anyString(), any(Duration.class));
		assertThat(keyCaptor.getAllValues().get(0)).isNotEqualTo(keyCaptor.getAllValues().get(1));
	}

	@Test
	void intervalZeroReleasesLockViaLuaCasInsteadOfRawDelete() throws Throwable {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked")
		ValueOperations<String, String> ops = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(ops);
		when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);

		RepeatSubmitAspect aspect = new RepeatSubmitAspect(redis);
		RepeatSubmit ann = mockAnnotation(0L);

		TenantContext.set("000000");
		aspect.around(mockJoinPoint(new PlainPayload("bob", 30)), ann);

		ArgumentCaptor<String> tokenCaptor = ArgumentCaptor.forClass(String.class);
		ArgumentCaptor<Duration> ttlCaptor = ArgumentCaptor.forClass(Duration.class);
		verify(ops).setIfAbsent(anyString(), tokenCaptor.capture(), ttlCaptor.capture());
		assertThat(tokenCaptor.getValue()).isNotEqualTo("1").hasSizeGreaterThanOrEqualTo(16);
		assertThat(ttlCaptor.getValue()).isEqualTo(Duration.ofSeconds(30));

		verify(redis, never()).delete(anyString());
		verify(redis).execute(any(RedisScript.class), anyList(), org.mockito.ArgumentMatchers.eq(tokenCaptor.getValue()));
	}

	@Test
	void servletAndMultipartArgsAreExcludedWhileDistinctPayloadsDiffer() throws Throwable {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked")
		ValueOperations<String, String> ops = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(ops);
		when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);

		RepeatSubmitAspect aspect = new RepeatSubmitAspect(redis);
		RepeatSubmit ann = mockAnnotation(3000L);
		TenantContext.set("000000");

		aspect.around(mockJoinPoint(new PlainPayload("alice", 20)), ann);
		aspect.around(mockJoinPoint(
			new PlainPayload("alice", 20),
			mock(jakarta.servlet.ServletRequest.class),
			mock(jakarta.servlet.ServletResponse.class),
			mock(org.springframework.web.multipart.MultipartFile.class)
		), ann);
		aspect.around(mockJoinPoint(new PlainPayload("bob", 99)), ann);

		ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
		verify(ops, org.mockito.Mockito.times(3)).setIfAbsent(keyCaptor.capture(), anyString(), any(Duration.class));
		List<String> keys = keyCaptor.getAllValues();
		assertThat(keys.get(0)).isEqualTo(keys.get(1));
		assertThat(keys.get(0)).isNotEqualTo(keys.get(2));
	}

	@Test
	void duplicateSubmitThrowsServiceExceptionAndIntervalPositiveSkipsUnlock() throws Throwable {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked")
		ValueOperations<String, String> ops = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(ops);
		when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true, false);

		RepeatSubmitAspect aspect = new RepeatSubmitAspect(redis);
		RepeatSubmit ann = mockAnnotation(5000L);

		TenantContext.clear();
		Object res = aspect.around(mockJoinPoint(
			new PlainPayload("carol", 28),
			mock(jakarta.servlet.ServletRequest.class),
			mock(jakarta.servlet.ServletResponse.class),
			mock(org.springframework.web.multipart.MultipartFile.class)
		), ann);
		assertThat(res).isEqualTo("ok");

		ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
		ArgumentCaptor<Duration> ttlCaptor = ArgumentCaptor.forClass(Duration.class);
		verify(ops).setIfAbsent(keyCaptor.capture(), anyString(), ttlCaptor.capture());
		assertThat(keyCaptor.getValue()).startsWith("mugsun:repeat:default:anon:com.mugsun.boot.DemoController.submit:");
		assertThat(ttlCaptor.getValue()).isEqualTo(Duration.ofMillis(5000L));
		verify(redis, never()).execute(any(RedisScript.class), anyList(), any());

		org.assertj.core.api.Assertions.assertThatThrownBy(() -> aspect.around(mockJoinPoint(new PlainPayload("carol", 28)), ann))
			.isInstanceOf(com.mugsun.core.tool.exception.ServiceException.class)
			.hasMessage("请勿重复提交");
	}

	/** 不可序列化参数按元素回退 toString，且多参数逗号分隔防拼接碰撞 */
	static final class UnserializableArg {
		private final String tag;

		UnserializableArg(String tag) {
			this.tag = tag;
		}

		public String getBoom() {
			throw new IllegalStateException("no json");
		}

		@Override
		public String toString() {
			return tag;
		}
	}

	@Test
	void multiArgCommaSeparatorAndPerElementFallbackPreventCollisions() throws Throwable {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked")
		ValueOperations<String, String> ops = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(ops);
		when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);

		RepeatSubmitAspect aspect = new RepeatSubmitAspect(redis);
		RepeatSubmit ann = mockAnnotation(3000L);
		TenantContext.set("000000");

		// 两个不可序列化参数 ("a","bc") vs ("ab","c")：若缺少逗号分隔则拼接均为 "abc" 会产生哈希碰撞
		aspect.around(mockJoinPoint(new UnserializableArg("a"), new UnserializableArg("bc")), ann);
		aspect.around(mockJoinPoint(new UnserializableArg("ab"), new UnserializableArg("c")), ann);
		// 一个不可序列化参数不影响同调用中的正常 DTO 按字段序列化
		aspect.around(mockJoinPoint(new UnserializableArg("x"), new PlainPayload("alice", 1)), ann);
		aspect.around(mockJoinPoint(new UnserializableArg("x"), new PlainPayload("alice", 2)), ann);

		ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
		verify(ops, org.mockito.Mockito.times(4)).setIfAbsent(keyCaptor.capture(), anyString(), any(Duration.class));
		List<String> keys = keyCaptor.getAllValues();
		assertThat(keys.get(0)).isNotEqualTo(keys.get(1));
		assertThat(keys.get(2)).isNotEqualTo(keys.get(3));
	}

	record PatchPayload(Long id, Boolean enabled, tools.jackson.databind.JsonNode types) {
	}

	@Test
	void omittedNullAndExplicitJsonNullNodeProduceDistinctLockKeys() throws Throwable {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked")
		ValueOperations<String, String> ops = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(ops);
		when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);

		tools.jackson.databind.ObjectMapper sharedMapper = com.mugsun.boot.support.TestJson.prodObjectMapper();
		@SuppressWarnings("unchecked")
		org.springframework.beans.factory.ObjectProvider<tools.jackson.databind.ObjectMapper> provider =
			mock(org.springframework.beans.factory.ObjectProvider.class);
		when(provider.getIfAvailable()).thenReturn(sharedMapper);

		RepeatSubmitAspect aspect = new RepeatSubmitAspect(redis, provider);
		RepeatSubmit ann = mockAnnotation(3000L);
		TenantContext.set("000000");

		aspect.around(mockJoinPoint(new PatchPayload(1L, true, null)), ann);
		aspect.around(mockJoinPoint(new PatchPayload(1L, true, tools.jackson.databind.node.NullNode.getInstance())), ann);

		ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
		verify(ops, org.mockito.Mockito.times(2)).setIfAbsent(keyCaptor.capture(), anyString(), any(Duration.class));
		List<String> keys = keyCaptor.getAllValues();
		assertThat(keys.get(0)).isNotEqualTo(keys.get(1));
		// 确保切面使用 copy()，未污染共享的 Spring ObjectMapper 对 NullNode 的正常序列化
		assertThat(sharedMapper.writeValueAsString(tools.jackson.databind.node.NullNode.getInstance())).isEqualTo("null");
	}

	@Test
	void resolveUserUsesLoginIdWhenPresentAndFallsBackToAnonWhenNull() throws Throwable {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked")
		ValueOperations<String, String> ops = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(ops);
		when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);

		RepeatSubmitAspect aspect = new RepeatSubmitAspect(redis);
		RepeatSubmit ann = mockAnnotation(3000L);
		TenantContext.set("000000");

		try (var stp = org.mockito.Mockito.mockStatic(cn.dev33.satoken.stp.StpUtil.class)) {
			stp.when(cn.dev33.satoken.stp.StpUtil::getLoginIdDefaultNull).thenReturn("10086", (Object) null);
			aspect.around(mockJoinPoint(new PlainPayload("alice", 20)), ann);
			aspect.around(mockJoinPoint(new PlainPayload("alice", 20)), ann);
		}

		ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
		verify(ops, org.mockito.Mockito.times(2)).setIfAbsent(keyCaptor.capture(), anyString(), any(Duration.class));
		List<String> keys = keyCaptor.getAllValues();
		assertThat(keys.get(0)).startsWith("mugsun:repeat:000000:10086:");
		assertThat(keys.get(1)).startsWith("mugsun:repeat:000000:anon:");
	}
}
