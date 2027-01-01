package com.mugsun.boot.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** 登录公开白名单段感知匹配 */
class LoginPublicPathsTest {

	@ParameterizedTest
	@ValueSource(strings = {
		"/ping", "/ping/",
		"/auth/login", "/auth/login/",
		"/auth/sm2-public-key",
		"/auth/logout",
		"/app/auth/login",
		"/app/auth/logout",
		"/app/auth/sms-code",
		"/app/auth/sms-login",
		"/app/auth/wechat-miniapp",
		"/oauth2/token", "/oauth2/authorize",
		"/csp-report",
		"/actuator/health", "/actuator/health/liveness", "/actuator/info",
		"/auth/captcha/config", "/app/captcha/generate",
		"/auth/avatar/raw/42",
		"/system/richtext/image/raw/42/0123456789abcdef0123456789abcdef.png",
		"/auth/social/render/github",
		"/open/ping", "/open/user/list",
		"/v1/models", "/v1/chat/completions",
		"/track/collect", "/track/config",
		"/file/mugsun/public/a.png",
		"/v3/api-docs", "/v3/api-docs/springdoc",
		"/swagger-ui/index.html", "/webjars/swagger-ui/swagger-ui.css"
	})
	@DisplayName("白名单路径公开")
	void publicPaths(String path) {
		assertThat(LoginPublicPaths.isPublic(path)).as(path).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"/auth/captcha/unknown", "/app/captcha/unknown", "/auth/avatar/raw/a/b",
		"/auth/social/render/a/b", "/app/auth/login/extra",
		"/auth/info",
		"/auth/update-password",
		"/auth/account/delete",
		"/auth/social/bind",
		"/app/auth/me",
		"/app/auth/account/delete",
		"/oauth2/authorize/info",
		"/oauth2/authorize/confirm",
		"/actuator",
		"/actuator/metrics",
		"/actuator/prometheus",
		"/actuatorx/health",
		"/openx/ping",
		"/v1x/models",
		"/system/user/list",
		"/system/track/app/list",
		"/auth/avatar/upload",
		"/system/richtext/image/upload",
		"/system/richtext/image"
	})
	@DisplayName("非白名单须登录")
	void protectedPaths(String path) {
		assertThat(LoginPublicPaths.isPublic(path)).as(path).isFalse();
	}

	@Test
	@DisplayName("空/null 不公开，且根路径 / 保留不截断")
	void nullOrEmptyNotPublic() {
		assertThat(LoginPublicPaths.isPublic(null)).isFalse();
		assertThat(LoginPublicPaths.isPublic("")).isFalse();
		assertThat(LoginPublicPaths.isPublic(null, true)).isFalse();
		assertThat(LoginPublicPaths.isPublic("", true)).isFalse();
		assertThat(LoginPublicPaths.stripTrailingSlash("/")).isEqualTo("/");
		assertThat(LoginPublicPaths.stripTrailingSlash("/ping/")).isEqualTo("/ping");
		// 含路径穿越或非法编码导致归一化返回 null 的路径一律不放行
		assertThat(LoginPublicPaths.isPublic("/ping/../admin")).isFalse();
		assertThat(LoginPublicPaths.isPublic("/ping/%zz")).isFalse();
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"/v3/api-docs", "/v3/api-docs/springdoc", "/v3/api-docs/",
		"/swagger-ui", "/swagger-ui/index.html",
		"/doc.html", "/swagger-ui.html",
		"/webjars/swagger-ui/swagger-ui.css"
	})
	@DisplayName("生产判定下文档路径不公开（非生产仍公开）")
	void docPathsNotPublicInProduction(String path) {
		assertThat(LoginPublicPaths.isPublic(path, true)).as(path).isFalse();
		assertThat(LoginPublicPaths.isPublic(path, false)).as(path).isTrue();
		assertThat(LoginPublicPaths.isPublic(path)).as(path).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"/ping", "/auth/login", "/auth/captcha/config",
		"/actuator/health", "/open/ping", "/v1/models", "/webjars/some-other-lib/a.css"
	})
	@DisplayName("生产判定不影响非文档公开路径")
	void nonDocPathsStillPublicInProduction(String path) {
		assertThat(LoginPublicPaths.isPublic(path, true)).as(path).isTrue();
	}
}
