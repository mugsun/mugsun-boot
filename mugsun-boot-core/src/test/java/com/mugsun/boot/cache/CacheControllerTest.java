package com.mugsun.boot.cache;

import cn.dev33.satoken.exception.NotPermissionException;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.tool.exception.ServiceException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 缓存管理放行范围：只有 mugsun: 开头的普通业务键；登录令牌键与 OAuth 令牌键
 * 无论从分组、列键、看值还是删除走，都进不来（键名后缀本身就是可用的令牌）。
 */
class CacheControllerTest {

	@ParameterizedTest
	@ValueSource(strings = {"mugsun:serial:2026", "mugsun:dict:1", "mugsun:config"})
	void ordinaryMugsunKeysAreAllowed(String key) {
		assertThat(CacheController.allowedKey(key)).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = {"Authorization:login:token:abc123", "Authorization:login:session:abc123",
		"mugsun:oauth:token:abc123", "mugsun:oauth:refresh:abc123", "mugsun:oauth:code:abc123",
		"mugsun:auth:refresh:rt123", "mugsun:auth:refresh:access:at123", "mugsun:auth:refresh:family:f1",
		"mugsun:2fa:1001", "mugsun:forget:code:13800000000", "mugsun:forget:throttle:13800000000",
		"mugsun:ws:ticket:tk123", "mugsun:oss:presigned:ticket1", "mugsun:captcha:v2:c1",
		"mugsun:social:state:s1", "mugsun:login:lock:admin", "mugsun:repeat:u1:m1:h1",
		"mugsun:rl:dyn:k1", "mugsun:demo:rl:127.0.0.1", "mugsun:register:rl:ip1",
		"mugsun:sms:throttle:138", "mugsun:crypto:bootstrap:rl:ip1",
		"mugsun:track:visual-token:abcdef0123456789", "mugsun:track:visual-draft:abcdef",
		"mugsun:track:rl:app1", "mugsun:track:lock:uv-backfill", "mugsun:track:stream:events",
		"otherapp:serial:1", "sys:serial:1", ""})
	void credentialAndForeignKeysAreDenied(String key) {
		assertThat(CacheController.allowedKey(key)).isFalse();
	}

	@Test
	void nullKeyIsDenied() {
		assertThat(CacheController.allowedKey(null)).isFalse();
	}

	@Test
	void nonSuperAdminIsRejectedWithoutTouchingRedis() {
		StringRedisTemplate redis = Mockito.mock(StringRedisTemplate.class);
		CacheController controller = new CacheController(redis);

		assertThatThrownBy(() -> controller.value("mugsun:dict:1"))
			.isInstanceOf(NotPermissionException.class);
		verifyNoInteractions(redis);
	}

	@Test
	void valueRejectsCredentialKeyWithoutTouchingRedis() {
		StringRedisTemplate redis = Mockito.mock(StringRedisTemplate.class);
		CacheController controller = new CacheController(redis);

		try (MockedStatic<TenantContext> tc = Mockito.mockStatic(TenantContext.class)) {
			tc.when(TenantContext::requirePlatformSuperAdmin).thenAnswer(inv -> null);
			assertThatThrownBy(() -> controller.value("Authorization:login:token:abc123"))
				.isInstanceOf(ServiceException.class);
			assertThatThrownBy(() -> controller.value("mugsun:oauth:token:abc123"))
				.isInstanceOf(ServiceException.class);
		}
		verifyNoInteractions(redis);
	}

	@Test
	void removeRejectsWholeBatchWhenOneKeyIsOutOfRange() {
		StringRedisTemplate redis = Mockito.mock(StringRedisTemplate.class);
		CacheController controller = new CacheController(redis);

		try (MockedStatic<TenantContext> tc = Mockito.mockStatic(TenantContext.class)) {
			tc.when(TenantContext::requirePlatformSuperAdmin).thenAnswer(inv -> null);
			assertThatThrownBy(() -> controller.remove(List.of("mugsun:serial:1", "mugsun:oauth:token:x")))
				.isInstanceOf(ServiceException.class);
		}
		verifyNoInteractions(redis);
	}

	@Test
	void keysRejectsWildcardGroup() {
		StringRedisTemplate redis = Mockito.mock(StringRedisTemplate.class);
		CacheController controller = new CacheController(redis);

		try (MockedStatic<TenantContext> tc = Mockito.mockStatic(TenantContext.class)) {
			tc.when(TenantContext::requirePlatformSuperAdmin).thenAnswer(inv -> null);
			for (String bad : List.of("mugsun:*", "mugsun:dict?", "mugsun:dict[0]", "mugsun:dict]",
				"mugsun:dict{a}", "mugsun:dict}", "   ", "", "Authorization:login", "mugsun:auth", "mugsun")) {
				assertThat(CacheController.allowedGroup(bad)).as("bad group=%s", bad).isFalse();
				assertThatThrownBy(() -> controller.keys(bad))
					.isInstanceOf(ServiceException.class);
			}
			assertThat(CacheController.allowedGroup(null)).isFalse();
			assertThatThrownBy(() -> controller.keys(null)).isInstanceOf(ServiceException.class);
		}
		assertThat(CacheController.allowedGroup("mugsun:dict")).isTrue();
		assertThat(CacheController.allowedGroup("mugsun:dict:sub")).isTrue();
		assertThat(CacheController.allowedKey("   ")).isFalse();
		assertThat(CacheController.allowedKey("mugsun:dictextra")).isFalse();
		verifyNoInteractions(redis);
	}

	@Test
	void removeHandlesNullAndEmptyListWithoutTouchingRedis() {
		StringRedisTemplate redis = Mockito.mock(StringRedisTemplate.class);
		CacheController controller = new CacheController(redis);

		try (MockedStatic<TenantContext> tc = Mockito.mockStatic(TenantContext.class)) {
			tc.when(TenantContext::requirePlatformSuperAdmin).thenAnswer(inv -> null);
			assertThat(controller.remove(null).isSuccess()).isTrue();
			assertThat(controller.remove(List.of()).isSuccess()).isTrue();
		}
		verifyNoInteractions(redis);
	}

	@Test
	void removeDeletesAllowlistedBatch() {
		StringRedisTemplate redis = Mockito.mock(StringRedisTemplate.class);
		CacheController controller = new CacheController(redis);
		List<String> keys = List.of("mugsun:dict:1", "mugsun:serial:2026");

		try (MockedStatic<TenantContext> tc = Mockito.mockStatic(TenantContext.class)) {
			tc.when(TenantContext::requirePlatformSuperAdmin).thenAnswer(inv -> null);
			assertThat(controller.remove(keys).isSuccess()).isTrue();
		}
		Mockito.verify(redis).delete(keys);
	}

}
