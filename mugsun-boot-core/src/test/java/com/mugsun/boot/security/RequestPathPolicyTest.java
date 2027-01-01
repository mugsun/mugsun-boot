package com.mugsun.boot.security;

import com.mugsun.boot.demo.DemoReadOnlyPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

class RequestPathPolicyTest {
	@ParameterizedTest
	@ValueSource(strings = {"GET", "HEAD", "OPTIONS", "head"})
	void readVerbClassificationAgreesAcrossPolicies(String method) {
		assertThat(HttpMethodClassifier.isReadMethod(method)).isTrue();
		assertThat(EndpointSecurityPolicies.isPublic(method, "/auth/sm2-public-key")).isTrue();
		assertThat(EndpointSecurityPolicies.requiresTenant(method, "/auth/sm2-public-key")).isFalse();
		assertThat(new DemoReadOnlyPolicy(false).isAllowed(method, "/system/user/page", false)).isTrue();
	}

	@Test
	void unknownMethodsAndWritesAreNotReads() {
		assertThat(HttpMethodClassifier.isReadMethod(null)).isFalse();
		for (String method : java.util.List.of("POST", "PATCH", "DELETE", "v1")) {
			assertThat(HttpMethodClassifier.isReadMethod(method)).isFalse();
			assertThat(LoginPublicPaths.isPublic(method, "/auth/sm2-public-key", false)).isFalse();
		}
	}

	@Test
	void contextBoundaryMatrixParametersDuplicateAndTrailingSlashes() {
		var req = new MockHttpServletRequest("POST", "/s1//auth;v=v1///login;v=v1//");
		req.setContextPath("/s1");
		assertThat(RequestPathPolicy.path(req)).isEqualTo("/auth/login");
		assertThat(ForceChangePasswordInterceptor.normalize(req)).isEqualTo("/auth/login");
		assertThat(LoginPublicPaths.isPublic("POST", RequestPathPolicy.withinApp(req), false)).isTrue();
		assertThat(new DemoReadOnlyPolicy(false).isAllowed("POST", RequestPathPolicy.withinApp(req), false)).isTrue();
		req.setRequestURI("/s1");
		assertThat(RequestPathPolicy.path(req)).isEqualTo("/");
		req.setRequestURI("/s11/auth/login");
		assertThat(RequestPathPolicy.path(req)).isEqualTo("/s11/auth/login");
	}

	@ParameterizedTest
	@ValueSource(strings = {"/auth/../login", "/auth/%2e/login", "/auth/%", "/auth/\\login", "/auth/login%3Bv"})
	void ambiguousPathsAreNotAllowed(String path) {
		assertThat(RequestPathPolicy.normalize(path)).isNull();
		assertThat(LoginPublicPaths.isPublic("POST", path, false)).isFalse();
		assertThat(new DemoReadOnlyPolicy(false).isAllowed("POST", path, false)).isFalse();
	}
}
