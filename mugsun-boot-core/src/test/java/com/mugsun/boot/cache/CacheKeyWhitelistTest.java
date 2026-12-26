package com.mugsun.boot.cache;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link CacheKeyWhitelist} 独立白名单校验与 {@link CacheController} 委托一致性测试。
 */
class CacheKeyWhitelistTest {

	@ParameterizedTest
	@ValueSource(strings = {
		"mugsun:serial", "mugsun:serial:2026",
		"mugsun:dict", "mugsun:dict:sys_status",
		"mugsun:config", "mugsun:config:site",
		"mugsun:param", "mugsun:param:upload",
		"mugsun:region", "mugsun:region:tree"
	})
	@DisplayName("白名单内业务键与分组被放行")
	void allowlistedKeysAndGroupsPass(String key) {
		assertThat(CacheKeyWhitelist.allowedKey(key)).isTrue();
		assertThat(CacheKeyWhitelist.allowedGroup(key)).isTrue();
		assertThat(CacheController.allowedKey(key)).isTrue();
		assertThat(CacheController.allowedGroup(key)).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"", "   ", "mugsun", "mugsun:dictextra", "mugsun:auth:refresh:1",
		"mugsun:oauth:token:1", "mugsun:track:rl:1", "Authorization:login:token:1",
		"mugsun:dict*", "mugsun:dict?", "mugsun:dict[0]", "mugsun:dict]",
		"mugsun:dict{a}", "mugsun:dict}"
	})
	@DisplayName("非白名单前缀与通配符分组一律拒绝")
	void nonAllowlistedOrWildcardGroupsAreRejected(String group) {
		assertThat(CacheKeyWhitelist.allowedGroup(group)).isFalse();
		assertThat(CacheController.allowedGroup(group)).isFalse();
	}

	@Test
	@DisplayName("CacheController.ALLOWED_GROUPS 与 CacheKeyWhitelist 指向同一不可变清单")
	void controllerDelegatesToWhitelist() {
		assertThat(CacheController.ALLOWED_GROUPS).isSameAs(CacheKeyWhitelist.ALLOWED_GROUPS);
		assertThat(CacheKeyWhitelist.allowedKey(null)).isFalse();
		assertThat(CacheKeyWhitelist.allowedGroup(null)).isFalse();
	}
}
