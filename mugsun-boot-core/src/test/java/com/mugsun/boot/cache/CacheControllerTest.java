package com.mugsun.boot.cache;

import com.mugsun.core.tool.exception.ServiceException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
		"otherapp:serial:1", "sys:serial:1", ""})
	void credentialAndForeignKeysAreDenied(String key) {
		assertThat(CacheController.allowedKey(key)).isFalse();
	}

	@Test
	void nullKeyIsDenied() {
		assertThat(CacheController.allowedKey(null)).isFalse();
	}

	@Test
	void valueRejectsCredentialKeyWithoutTouchingRedis() {
		StringRedisTemplate redis = Mockito.mock(StringRedisTemplate.class);
		CacheController controller = new CacheController(redis);

		assertThatThrownBy(() -> controller.value("Authorization:login:token:abc123"))
			.isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> controller.value("mugsun:oauth:token:abc123"))
			.isInstanceOf(ServiceException.class);
		verifyNoInteractions(redis);
	}

	@Test
	void removeRejectsWholeBatchWhenOneKeyIsOutOfRange() {
		StringRedisTemplate redis = Mockito.mock(StringRedisTemplate.class);
		CacheController controller = new CacheController(redis);

		assertThatThrownBy(() -> controller.remove(List.of("mugsun:serial:1", "mugsun:oauth:token:x")))
			.isInstanceOf(ServiceException.class);
		verifyNoInteractions(redis);
	}

	@Test
	void keysRejectsWildcardGroup() {
		StringRedisTemplate redis = Mockito.mock(StringRedisTemplate.class);
		CacheController controller = new CacheController(redis);

		assertThatThrownBy(() -> controller.keys("mugsun:*"))
			.isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> controller.keys("Authorization:login"))
			.isInstanceOf(ServiceException.class);
		verifyNoInteractions(redis);
	}

}
